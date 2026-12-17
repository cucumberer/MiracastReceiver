package top.jast.miracastreceiver.direct

import android.content.Context
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import top.jast.miracastreceiver.util.Diagnostics

/** Main-thread, service-owned. Construction must not touch Wi-Fi or create a group. */
internal class DirectController(
    private val context: Context,
    dispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
    private val open: (Context, () -> Unit, () -> Unit) -> P2pRadio = ::P2pSession,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
    private val linkChanged: (Link?) -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + dispatcher)
    private var p2p: P2pRadio? = null
    private var hotspot: LocalHotspot? = null
    private var monitor: Job? = null
    private val changes = Channel<Unit>(Channel.CONFLATED)
    private var generation = 0
    private var scanUntil = 0L
    private var connectUntil = 0L
    private var creating = false
    private var busy = false
    private var link: Link? = null
    private var groupActive = false
    var groupFrequencyMHz: Int? = null
        private set
    private var lastGroup = ""
    var peers: List<Peer> = emptyList()
        private set
    var message = "LAN mode • Choose a network action to begin."
        private set
    var details = ""
        private set
    var preferDirect = true
        private set
    val preferredLink get() = link.takeIf { preferDirect }

    private fun report(text: String) {
        message = text
        Diagnostics.log(text)
    }

    private fun setLink(value: Link?) {
        if (link == value) return
        link = value
        Diagnostics.log("Direct link • ${value ?: "none"}")
        linkChanged(preferredLink)
    }

    fun togglePriority() {
        preferDirect = !preferDirect
        report(if (preferDirect) "Prefer direct interface when available" else "Use SDK default network order")
        linkChanged(preferredLink)
    }

    private fun session(): P2pRadio {
        p2p?.let { return it }
        val current = ++generation
        val radio = open(context, { changes.trySend(Unit) }) {
            if (current == generation) {
                releaseChannel()
                report("P2P channel lost • Refresh to reconnect")
            }
        }
        p2p = radio
        return radio
    }

    private fun problem(e: Exception) = when (e) {
        is TimeoutCancellationException -> "Timed out • Refresh and check the network"
        is SecurityException -> "Access denied • Check Nearby devices and precise Location"
        is DirectError -> e.message.orEmpty()
        else -> "Android network error • ${e.javaClass.simpleName}"
    }

    private fun command(label: String, block: suspend () -> Unit) {
        if (busy) return report("Network operation pending • Please wait")
        busy = true
        monitor?.cancel()
        report(label)
        scope.launch {
            try {
                block()
            } catch (e: Exception) {
                if (e is CancellationException && e !is TimeoutCancellationException) throw e
                report("$label • ${problem(e)}")
            } finally {
                busy = false
                if (isActive && p2p != null) watchGroup()
            }
        }
    }

    fun refresh() {
        if (hotspot != null) return report("Stop the hotspot first")
        command("Checking Wi-Fi Direct") {
            val session = session()
            readGroup(session)
            if (groupActive) report("Current Wi-Fi Direct group")
            else report(if (connectUntil == 0L) "No current group" else "Waiting for group")
        }
    }

    fun scan() {
        if (hotspot != null) return report("Stop the hotspot first")
        command("Starting peer discovery") {
            val session = session()
            peers = emptyList()
            session.scan()
            scanUntil = clock() + 45000
            report("Scanning for 45 seconds • Open Wi-Fi Direct on the peer")
        }
    }

    fun create() = form(null)
    fun connect(peer: Peer) = form(peer)

    private fun form(peer: Peer?) {
        if (hotspot != null) return report("Stop the hotspot first")
        command(if (peer == null) "Creating group" else "Inviting peer") {
            if (connectUntil != 0L) throw DirectError("Connection pending • Cancel or wait")
            val session = session()
            readGroup(session)
            if (groupActive) {
                report("Existing group • Disconnect before forming a different group")
                return@command
            }
            if (peer == null) {
                stopScan()
                session.create()
            } else {
                // AOSP Android 14 STOP_DISCOVERY flushes supplicant peers in InactiveState.
                // CONNECT stops discovery itself, after validating the peer. Keep the
                // framework scan intact until that request is accepted.
                if (scanUntil == 0L || clock() >= scanUntil) {
                    throw DirectError("Scan expired • Discover peers again")
                }
                peers = session.peers()
                val current = peers.firstOrNull { it.address == peer.address }
                    ?: throw DirectError("Selected peer disappeared • Choose again or rescan")
                if (session !== p2p) return@command
                session.connect(current)
                clearScan()
            }
            creating = peer == null
            connectUntil = clock() + if (creating) 30000 else 120000
            report(if (creating) "Request accepted • Waiting for group" else "Invitation sent • Accept on peer")
        }
    }

    private fun stopScan() {
        if (scanUntil != 0L) runCatching { p2p?.stopScan() }
        clearScan()
    }

    private fun clearScan() {
        scanUntil = 0L
        peers = emptyList()
    }

    private suspend fun readGroup(session: P2pRadio) {
        val group = session.group()
        if (session !== p2p) return
        groupFrequencyMHz = group?.frequencyMHz
        if (group == null) {
            if (groupActive) report("Group disconnected")
            groupActive = false
            details = ""
            lastGroup = ""
            setLink(null)
            return
        }
        val owner = group.isGroupOwner
        val ownerIp = group.ownerIp
        val name = group.name
        val local = group.local
        val role = if (owner) "Group Owner" else "P2P client"
        val address = local?.ip ?: ownerIp?.takeIf { owner } ?: "waiting for IPv4"
        val summary = "$role • ${name ?: local?.name ?: "unknown interface"} • $address" +
            " • peers ${group.peerCount}" + (group.frequencyMHz?.let { " • $it MHz" } ?: "")
        if (summary != lastGroup) {
            Diagnostics.log(summary)
            lastGroup = summary
        }
        details = buildString {
            appendLine(summary)
            appendLine("SSID  ${group.networkName ?: "unavailable"}")
            if (owner) {
                val key = group.passphrase?.takeIf { it.length >= 8 && it.any { char -> char != '*' } }
                append("Password  ${key ?: "unavailable • try local hotspot"}")
            } else append("Owner IP  ${ownerIp ?: "pending"}")
        }
        if (!groupActive || connectUntil != 0L) {
            report(if (creating && !owner) "TV joined as client • Disconnect and create a group"
                else if (owner) "Join the SSID in ordinary Wi-Fi settings, then open Cast+"
                else "Peer connected • Try wireless projection")
        }
        groupActive = true
        connectUntil = 0
        creating = false
        setLink(local)
    }

    private fun watchGroup() {
        val session = p2p ?: return
        monitor = scope.launch {
            while (isActive && session === p2p) {
                try {
                    readGroup(session)
                    val now = clock()
                    if (scanUntil != 0L) {
                        if (now >= scanUntil) {
                            stopScan()
                            report("Scan finished • Discover peers to refresh the list")
                        } else {
                            val found = session.peers()
                            if (found.size != peers.size) Diagnostics.log("Peers found • ${found.size}")
                            peers = found
                        }
                    }
                    if (connectUntil != 0L && now >= connectUntil) {
                        connectUntil = 0
                        creating = false
                        report("No group reported before timeout • Refresh or retry")
                    }
                } catch (e: Exception) {
                    if (e is CancellationException && e !is TimeoutCancellationException) throw e
                    report(problem(e))
                    releaseChannel()
                    return@launch
                }
                // Connection broadcasts can precede IP provisioning or be missed on vendor ROMs.
                val interval = when {
                    connectUntil != 0L || (groupActive && link == null) -> 1000L
                    scanUntil != 0L -> 2500L
                    groupActive -> 6000L
                    else -> null
                }
                if (interval == null) changes.receive() else withTimeoutOrNull(interval) { changes.receive() }
            }
        }
    }

    fun startHotspot() {
        if (Build.VERSION.SDK_INT < 26) return report("Hotspot requires Android 8+")
        if (hotspot != null) return report("Hotspot already requested")
        command("Starting local hotspot") {
            if (connectUntil != 0L || p2p?.group() != null) throw DirectError("Disconnect Wi-Fi Direct first")
            releaseChannel()
            val before = localLinks()
            val request = LocalHotspot(started = { ssid, password ->
                report("Hotspot active • Join in ordinary Wi-Fi settings")
                Diagnostics.log("Android reports hotspot state only • Check join errors on the tablet")
                monitor?.cancel()
                monitor = scope.launch {
                    val startedAt = clock()
                    var warned = false
                    while (isActive) {
                        val candidate = hotspotLink(before, localLinks())
                        if (candidate == null && !warned && clock() - startedAt >= 15000) {
                            warned = true
                            Diagnostics.log("Hotspot • No unique new wireless IPv4 after 15 seconds")
                        }
                        details = "Local hotspot • ${candidate ?: "interface uncertain • see diagnostics"}\n" +
                            "SSID  ${ssid ?: "unavailable"}\nPassword  ${password ?: "not provided"}"
                        setLink(candidate)
                        delay(3000)
                    }
                }
            }, ended = { reason -> endHotspot(reason) })
            hotspot = request
            try {
                request.start(context)
                monitor = scope.launch {
                    delay(30000)
                    endHotspot("Hotspot timed out")
                }
            } catch (e: Exception) {
                hotspot = null
                request.close()
                throw e
            }
        }
    }

    private fun endHotspot(reason: String) {
        monitor?.cancel()
        if (Build.VERSION.SDK_INT >= 26) hotspot?.close()
        hotspot = null
        details = ""
        setLink(null)
        report(reason)
    }

    /** Explicit user action only. Never remove an existing system group on startup or destruction. */
    fun disconnect() {
        if (hotspot != null) return endHotspot("Hotspot released")
        command("Disconnecting") {
            val session = session()
            stopScan()
            if (session.group() != null) {
                session.remove()
                withTimeout(15000) {
                    while (session.group() != null) delay(500)
                }
            } else if (connectUntil != 0L) session.cancel()
            releaseChannel()
            report("Direct network stopped • LAN mode")
        }
    }

    private fun releaseChannel() {
        monitor?.cancel()
        stopScan()
        generation++
        val old = p2p
        p2p = null
        runCatching { old?.close() }
        groupActive = false
        groupFrequencyMHz = null
        lastGroup = ""
        creating = false
        connectUntil = 0
        details = ""
        setLink(null)
    }

    fun close() {
        scope.cancel()
        if (hotspot != null) endHotspot("Hotspot released")
        releaseChannel()
    }
}
