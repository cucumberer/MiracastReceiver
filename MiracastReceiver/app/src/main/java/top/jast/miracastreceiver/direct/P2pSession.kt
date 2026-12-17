package top.jast.miracastreceiver.direct

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pDevice
import android.net.wifi.p2p.WifiP2pGroup
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.WifiP2pManager.ActionListener
import android.os.Build
import android.os.Looper
import androidx.core.content.ContextCompat
import top.jast.miracastreceiver.util.Diagnostics
import java.net.Inet4Address
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal class DirectError(message: String) : Exception(message)

internal class Peer(val name: String, val address: String, val status: Int, val supportsPbc: Boolean)

// Credentials never enter the event log or a data class's generated toString.
internal class Group(
    val isGroupOwner: Boolean, val name: String?, val networkName: String?,
    val passphrase: String?, val peerCount: Int, val ownerIp: String?, val local: Link?,
    val frequencyMHz: Int? = null
)

internal interface P2pRadio {
    suspend fun group(): Group?
    suspend fun peers(): List<Peer>
    suspend fun scan()
    suspend fun create()
    suspend fun connect(peer: Peer)
    suspend fun remove()
    suspend fun cancel()
    fun stopScan()
    fun close()
}

/** Only public Wi-Fi Direct operations. A successful action just acknowledges the request. */
@SuppressLint("MissingPermission") // The activity requests permissions. Revocation is handled by the controller.
internal class P2pSession(
    private val context: Context,
    changed: () -> Unit,
    disconnected: () -> Unit
) : P2pRadio {
    private val manager = context.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager
        ?: throw DirectError("Wi-Fi Direct unavailable on this TV")
    private val channel = manager.initialize(context, Looper.getMainLooper(), disconnected)
        ?: throw DirectError("Cannot open Wi-Fi Direct channel")

    // Treat broadcasts only as hints. Always read group and peers from the framework.
    private val events = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) = changed()
    }

    init {
        try {
            ContextCompat.registerReceiver(context, events, IntentFilter().apply {
                addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
                addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            }, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) {
            if (Build.VERSION.SDK_INT >= 27) channel.close()
            throw e
        }
    }

    private suspend fun <T> query(request: ((T) -> Unit) -> Unit): T = withTimeout(5000) {
        suspendCancellableCoroutine { continuation ->
            request { if (continuation.isActive) continuation.resume(it) }
        }
    }

    override suspend fun group(): Group? {
        val group = query<WifiP2pGroup?> { done -> manager.requestGroupInfo(channel) { done(it) } }
            ?: return null
        val info = query<WifiP2pInfo?> { done -> manager.requestConnectionInfo(channel) { done(it) } }
        val ownerIp = (info?.groupOwnerAddress as? Inet4Address)?.takeUnless { it.isAnyLocalAddress }?.hostAddress
        val name = group.getInterface()
        val link = groupLink(localLinks(), name, group.isGroupOwner, ownerIp)
        val frequency = if (Build.VERSION.SDK_INT >= 29) group.frequency.takeIf { it > 0 } else null
        return Group(group.isGroupOwner, name, group.networkName, group.passphrase,
            group.clientList.size, ownerIp, link, frequency)
    }

    override suspend fun peers(): List<Peer> = query { done ->
        manager.requestPeers(channel) { list ->
            done(list?.deviceList.orEmpty().mapIndexed { index, device ->
                Peer(device.deviceName?.takeIf { it.isNotBlank() } ?: "Peer ${index + 1}",
                    device.deviceAddress.orEmpty(), device.status, device.wpsPbcSupported())
            }.filter { it.address.isNotBlank() })
        }
    }

    private suspend fun action(request: (ActionListener) -> Unit) = withTimeout(10000) {
        suspendCancellableCoroutine<Unit> { continuation ->
            request(object : ActionListener {
                override fun onSuccess() {
                    if (continuation.isActive) continuation.resume(Unit)
                }
                override fun onFailure(reason: Int) {
                    val message = when (reason) {
                        WifiP2pManager.ERROR -> "Android rejected the request • No specific reason"
                        WifiP2pManager.BUSY -> "Busy. Check Wi-Fi and retry."
                        WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct unsupported"
                        else -> "Unknown Wi-Fi Direct error"
                    }
                    if (continuation.isActive) continuation.resumeWithException(DirectError("P2P $reason • $message"))
                }
            })
        }
    }

    override suspend fun scan() = action { manager.discoverPeers(channel, it) }
    override suspend fun create() = action { manager.createGroup(channel, it) }
    override suspend fun connect(peer: Peer) {
        val status = when (peer.status) {
            WifiP2pDevice.AVAILABLE -> "available"
            WifiP2pDevice.INVITED -> "invited"
            WifiP2pDevice.CONNECTED -> "connected"
            WifiP2pDevice.UNAVAILABLE -> "unavailable"
            WifiP2pDevice.FAILED -> "failed"
            else -> "unknown"
        }
        Diagnostics.log("P2P connect • Peer $status • Advertises push button ${peer.supportsPbc}")
        val config = WifiP2pConfig().apply {
            deviceAddress = peer.address
            wps.setup = WpsInfo.PBC
            // Prefer the TV as owner without forcing GO intent 15 on both sides.
            groupOwnerIntent = 14
        }
        action { manager.connect(channel, config, it) }
    }
    override suspend fun remove() = action { manager.removeGroup(channel, it) }
    override suspend fun cancel() = action { manager.cancelConnect(channel, it) }
    override fun stopScan() = manager.stopPeerDiscovery(channel, null)
    override fun close() {
        runCatching { context.unregisterReceiver(events) }
        if (Build.VERSION.SDK_INT >= 27) channel.close()
    }
}
