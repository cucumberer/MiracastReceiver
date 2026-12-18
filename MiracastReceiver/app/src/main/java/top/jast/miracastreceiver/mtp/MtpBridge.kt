package top.jast.miracastreceiver.mtp

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import top.jast.miracastreceiver.util.Diagnostics
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

internal data class BridgeStatus(
    val address: String = "",
    val devices: List<String> = emptyList(),
    val message: String = "Unlock the tablet and choose File transfer on USB.",
    val scanning: Boolean = false
)

/** Owned by UsbFtpService. All control operations run on Main, USB I/O on workers. */
internal class MtpBridge(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val usbIo = Dispatchers.IO.limitedParallelism(1)
    private val drives: MutableMap<String, MtpDrive> = ConcurrentHashMap()
    val root = Directory("/") { drives.values.map { it.root }.sortedBy { it.name } }
    private var server: LoopbackFtp? = null
    val port get() = server?.port
    private val schedule = UsbAutoScan()
    private var worker: Job? = null
    private var automatic = false
    private var requests = Channel<Unit>(Channel.CONFLATED)
    private val status = MutableStateFlow(BridgeStatus())
    val state: StateFlow<BridgeStatus> get() = status

    private fun report(message: String, scanning: Boolean = false, failure: Boolean = false) {
        status.value = BridgeStatus(server?.address.orEmpty(),
            drives.values.map { "${it.root.name}   •   ${it.capability}" }.sorted(), message, scanning)
        Diagnostics.usb(context, message, failure)
    }

    /** Polling also covers boxes that omit USB broadcasts when a player is in front. */
    fun start(auto: Boolean, manual: Boolean) {
        automatic = auto
        if (worker?.isActive == true) {
            if (manual) requests.trySend(Unit)
            return
        }
        val wake = Channel<Unit>(Channel.CONFLATED)
        requests = wake
        worker = scope.launch {
            val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
                ?: return@launch report("USB host service unavailable", failure = true)
            var force = manual
            report("Looking for USB devices…", true)
            while (isActive) {
                try {
                    refresh(manager, force)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    val error = "$SCAN_FAILED • ${usbFailure(e)}"
                    if (status.value.message != error) report(error, failure = true)
                }
                if (!automatic && drives.isEmpty()) return@launch
                force = withTimeoutOrNull(2500L) { wake.receive() } != null
            }
        }
    }

    private suspend fun refresh(manager: UsbManager, force: Boolean) {
        val devices = withContext(Dispatchers.IO) { manager.deviceList.values.filter { it.mtpPort() != null } }
        val attached = devices.map { it.deviceName }.toSet()
        schedule.retain(attached)
        val removed = drives.keys.filter { it !in attached }
        removed.forEach { key -> drives.remove(key)?.let { release(it) } }
        if (drives.isEmpty()) {
            server?.close()
            server = null
        }
        val changed = removed.isNotEmpty() || force || status.value.scanning
        val errors = mutableListOf<String>()
        var attempted = false
        for (device in devices) {
            val key = device.deviceName
            if (drives.containsKey(key)) continue
            val action = schedule.decide(key, manager.hasPermission(device),
                SystemClock.elapsedRealtime(), automatic, force)
            if (action == UsbAutoScan.Action.WAIT) continue
            attempted = true
            try {
                if (action == UsbAutoScan.Action.ASK) {
                    report("Allow USB access on the TV", true)
                    if (!requestAccess(manager, device)) {
                        errors.add("USB access denied or timed out • Scan to try again")
                        continue
                    }
                }
                report("Opening USB storage…", true)
                connect(manager, device)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                schedule.failed(key, SystemClock.elapsedRealtime())
                errors.add(when (e) {
                    is UsbBusy -> "USB busy • Close other MTP apps and reconnect"
                    is SecurityException -> "USB access denied • Reconnect and allow access"
                    is NoStorage -> "No storage • Unlock tablet and allow file access"
                    is NoPort -> "Cannot listen on ports 21 or 2121"
                    else -> "Opening device • ${usbFailure(e)}"
                })
            }
        }
        if (changed || attempted) {
            report(when {
                errors.isNotEmpty() -> errors.distinct().joinToString("\n")
                drives.isNotEmpty() -> "Ready • Use anonymous login and passive mode"
                automatic -> "Waiting for USB • Unlock tablet and select File transfer"
                removed.isNotEmpty() -> "USB disconnected • FTP stopped"
                else -> "No MTP device • Check USB data cable and File transfer"
            }, failure = errors.isNotEmpty())
        }
    }

    private companion object {
        const val SCAN_FAILED = "Could not scan USB devices • Reconnect and retry"
    }

    private class NoStorage : Exception()
    private class NoPort : Exception()

    private suspend fun connect(manager: UsbManager, device: UsbDevice) {
        var pending: MtpDrive? = null
        var listener: LoopbackFtp? = null
        val needServer = server == null
        val used = drives.values.map { it.root.name }.toSet()
        try {
            withContext(usbIo) {
                val drive = openDrive(manager, device, used)
                pending = drive
                val stores = drive.root.list().size
                if (stores == 0) throw NoStorage()
                Diagnostics.usb(context, "Storage count $stores • ${drive.diagnostics} • block $BLOCK")
                ensureActive()
                if (needServer) {
                    listener = try {
                        LoopbackFtp(root, trace = { Diagnostics.usb(context, it, trace = true) }) { message ->
                            Diagnostics.usb(context, message, failure = true)
                            scope.launch {
                                if (server != null) status.value = status.value.copy(message = message)
                            }
                        }
                    } catch (_: Exception) { throw NoPort() }
                }
            }
            drives[device.deviceName] = checkNotNull(pending)
            pending = null
            if (listener != null) {
                server = listener
                Diagnostics.usb(context, "FTP listening • port ${server?.port}")
                listener = null
            }
        } finally {
            listener?.close()
            pending?.let { release(it) }
        }
    }

    private suspend fun requestAccess(manager: UsbManager, device: UsbDevice): Boolean =
        withTimeoutOrNull(60_000) {
            val action = "${context.packageName}.USB_ACCESS.${UUID.randomUUID()}"
            val intent = Intent(action).setPackage(context.packageName)
            val callback = PendingIntent.getBroadcast(context, 0, intent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT)
            val done = CompletableDeferred<Unit>()
            val receiver = object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) {
                    if (intent.action == action) done.complete(Unit)
                }
            }
            ContextCompat.registerReceiver(context, receiver, IntentFilter(action), ContextCompat.RECEIVER_NOT_EXPORTED)
            try {
                manager.requestPermission(device, callback)
                while (!done.isCompleted) {
                    if (withTimeoutOrNull(1000L) { done.await() } != null) break
                    if (!manager.deviceList.containsKey(device.deviceName)) return@withTimeoutOrNull false
                    if (manager.hasPermission(device)) return@withTimeoutOrNull true
                }
                // Ignore intent extras. Verify the grant with the service for this exact device.
                manager.hasPermission(device)
            } finally {
                context.unregisterReceiver(receiver)
                callback.cancel()
            }
        } ?: false

    private fun release(drive: MtpDrive) {
        scope.launch(NonCancellable + usbIo) { runCatching { drive.close() } }
    }

    fun stop(message: String = "FTP stopped") {
        if (worker == null && server == null && drives.isEmpty()) return
        worker?.cancel()
        worker = null
        automatic = false
        schedule.clear()
        server?.close()
        server = null
        drives.values.forEach { release(it) }
        drives.clear()
        report(message)
    }

    fun close() {
        stop()
        scope.cancel()
    }
}
