package top.jast.miracastreceiver.direct

import java.net.Inet4Address
import java.net.NetworkInterface

internal data class Link(val name: String, val ip: String, val prefix: Int) {
    override fun toString() = "$name  $ip/$prefix"
}

internal fun localLinks(): List<Link> = runCatching {
    NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { nic ->
        runCatching {
            if (!nic.isUp || nic.isLoopback) return@flatMap emptyList()
            nic.interfaceAddresses.mapNotNull {
                val ip = it.address as? Inet4Address ?: return@mapNotNull null
                if (ip.isLoopbackAddress || ip.isLinkLocalAddress || ip.isAnyLocalAddress) null
                else Link(nic.name, ip.hostAddress ?: return@mapNotNull null, it.networkPrefixLength.toInt())
            }
        }.getOrDefault(emptyList())
    }
}.getOrDefault(emptyList())

/** A client's groupOwnerAddress belongs to the peer. Never report it as the TV's address. */
internal fun groupLink(links: List<Link>, name: String?, owner: Boolean, ownerIp: String?): Link? {
    val candidates = links.filter { it.name == name }
    return if (owner && ownerIp != null) {
        candidates.firstOrNull { it.ip == ownerIp } ?: links.singleOrNull { it.ip == ownerIp && name.isNullOrBlank() }
    } else candidates.singleOrNull()
}

/** LocalOnlyHotspotReservation exposes credentials but no interface. Avoid guessing between links. */
internal fun hotspotLink(before: List<Link>, now: List<Link>): Link? =
    (now - before.toSet()).filter { it.name.startsWith("wlan") || it.name.startsWith("ap") ||
        it.name.startsWith("swlan") || it.name.startsWith("softap") || it.name.startsWith("wifi") }
        .singleOrNull()
