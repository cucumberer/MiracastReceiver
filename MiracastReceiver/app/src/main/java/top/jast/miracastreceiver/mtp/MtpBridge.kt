package top.jast.miracastreceiver.mtp

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import top.jast.miracastreceiver.util.Diagnostics
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.coroutines.resume

internal data class BridgeStatus(
    val address: String = "",
    val devices: List<String> = emptyList(),
    val message: String = "Unlock the tablet and choose File transfer on USB.",
    val scanning: Boolean = false
)

/** Owned by the receiver service. All control operations run on Main, USB I/O on workers. */
internal class MtpBridge(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val usbIo = Dispatchers.IO.limitedParallelism(1)
    private val drives = ConcurrentHashMap<String, MtpDrive>()
    val root = Directory("/") { drives.values.map { it.root }.sortedBy { it.name } }
    private var server: LoopbackFtp? = null
    val port get() = server?.port
    private var scan: Job? = null
    private var monitor: Job? = null
    private val status = MutableStateFlow(BridgeStatus())
    val state: StateFlow<BridgeStatus> get() = status

    private fun report(message: String, scanning: Boolean = false) {
        status.value = BridgeStatus(server?.address.orEmpty(),
            drives.values.map { "${it.root.name}   •   ${it.capability}" }.sorted(), message, scanning)
        Diagnostics.log("USB FTP • $message")
    }

    fun start() {
        if (scan?.isActive == true) return
        scan = scope.launch {
            report("Looking for USB devices…", true)
            try {
                val manager = context.getSystemService(Context.USB_SERVICE) as? UsbManager
                    ?: return@launch report("USB host service unavailable")
                val devices = manager.deviceList.values.filter { it.mtpPort() != null }
                if (devices.isEmpty()) return@launch report("No MTP device • Check USB data cable and File transfer")
                val errors = mutableListOf<String>()
                for (device in devices) {
                    if (device.deviceName in drives.keys) continue
                    try {
                        if (!manager.hasPermission(device)) {
                            report("Allow USB access on the TV", true)
                            if (!requestAccess(manager, device)) {
                                errors.add("USB access denied or timed out")
                                continue
                            }
                        }
                        report("Opening USB storage…", true)
                        connect(manager, device)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        errors.add(when (e) {
                            is UsbBusy -> "USB busy • Close other MTP apps and reconnect"
                            is SecurityException -> "USB access denied • Reconnect and allow access"
                            is NoStorage -> "No storage • Unlock tablet and allow file access"
                            is NoPort -> "Cannot listen on ports 21 or 2121"
                            else -> usbFailure(e)
                        })
                    }
                }
                report(errors.distinct().joinToString("\n").ifEmpty { "Ready • Use anonymous login and passive mode" })
            } catch (_: CancellationException) {
                // Stopped while Android was asking for permission.
            } catch (_: Exception) {
                report("Could not scan USB devices • Reconnect and retry")
            }
        }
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
                if (drive.root.list().isEmpty()) throw NoStorage()
                ensureActive()
                if (needServer) {
                    listener = try {
                        LoopbackFtp(root) { message ->
                            scope.launch { if (server != null) report(message, scan?.isActive == true) }
                        }
                    } catch (_: Exception) { throw NoPort() }
                }
            }
            drives[device.deviceName] = checkNotNull(pending)
            pending = null
            if (listener != null) {
                server = listener
                listener = null
            }
            if (monitor == null) monitor = scope.launch { monitorDevices(manager) }
        } finally {
            listener?.close()
            pending?.let { release(it) }
        }
    }

    // Some TV firmwares miss USB detach broadcasts while the player is in front.
    private suspend fun monitorDevices(manager: UsbManager) {
        while (true) {
            delay(2000)
            val attached = withContext(Dispatchers.IO) {
                runCatching { manager.deviceList }.getOrNull()
            } ?: continue
            val removed = drives.keys.filter { it !in attached }
            removed.forEach { key -> drives.remove(key)?.let { release(it) } }
            if (drives.isEmpty() && scan?.isActive != true) {
                stop("USB disconnected • FTP stopped")
                return
            }
            if (removed.isNotEmpty()) report("USB device disconnected", scan?.isActive == true)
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
                done.await()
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
        scan?.cancel()
        monitor?.cancel()
        monitor = null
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
