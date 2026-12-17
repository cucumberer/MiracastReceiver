package top.jast.miracastreceiver.direct

import android.content.ContextWrapper
import android.net.wifi.p2p.WifiP2pDevice
import kotlinx.coroutines.Dispatchers
import org.junit.After
import org.junit.Assert.*
import org.junit.Test
import top.jast.miracastreceiver.util.Diagnostics

/** Drive framework events without sleeping or requiring an Android device. */
class DirectControllerTest {
    private val address = Link("p2p-wlan0-3", "192.168.77.1", 24)
    private val peer = Peer("Test tablet", "peer-id", WifiP2pDevice.AVAILABLE, true)
    private val radio = FakeRadio()
    private var now = 1L
    private var opened = 0
    private val requests = mutableListOf<Link?>()
    private lateinit var changed: () -> Unit
    private lateinit var lost: () -> Unit
    private val controller = DirectController(ContextWrapper(null), Dispatchers.Unconfined,
        open = { _, notify, disconnect ->
            opened++
            changed = notify
            lost = disconnect
            radio
        }, clock = { now }) { requests += it }

    private fun group(link: Link? = address, owner: Boolean = true) =
        Group(owner, address.name, "test-ssid", "test-secret", 1, "192.168.77.1", link, 5180)

    @After fun close() = controller.close()

    @Test fun startupDoesNotTouchTheRadioOrOverrideLan() {
        assertEquals(0, opened)
        assertTrue(requests.isEmpty())
    }

    @Test fun creationAcknowledgementAndDhcpAreSeparate() {
        controller.create()
        assertTrue(radio.created)
        assertTrue(controller.details.isEmpty())
        radio.group = group(null)
        changed()
        assertTrue(controller.details.contains("test-secret"))
        assertTrue(requests.isEmpty())
        radio.group = group()
        changed()
        changed()
        assertEquals(listOf(address), requests)
        assertTrue(controller.details.contains(address.name))
        assertTrue(controller.details.contains(address.ip))
        assertTrue(controller.details.contains("5180 MHz"))
        assertEquals(5180, controller.groupFrequencyMHz)
        assertFalse(Diagnostics.recent().contains("test-secret"))
        assertFalse(Diagnostics.recent().contains("test-ssid"))
        controller.togglePriority()
        controller.togglePriority()
        radio.group = null
        changed()
        assertEquals(listOf(address, null, address, null), requests)
        assertNull(controller.groupFrequencyMHz)
        assertTrue(controller.details.isEmpty())
    }

    @Test fun scanAndInviteUseSelectedPeerAndHandleNegotiatedClientRole() {
        radio.available = listOf(peer)
        controller.scan()
        controller.connect(controller.peers.single())
        assertSame(peer, radio.invited)
        assertEquals(0, radio.stopCalls)
        assertFalse(radio.scanning)
        assertTrue(controller.peers.isEmpty())
        radio.group = group(address.copy(ip = "192.168.77.9"), owner = false)
        changed()
        assertTrue(controller.details.contains("192.168.77.9"))
        assertTrue(controller.details.contains("Owner IP  192.168.77.1"))
        assertFalse(controller.details.contains("test-secret"))
        assertFalse(Diagnostics.recent().contains(peer.address))
    }

    @Test fun staleSelectionDoesNotInviteADifferentPeerWithTheSameName() {
        radio.available = listOf(peer)
        controller.scan()
        val selected = controller.peers.single()
        radio.available = listOf(Peer(peer.name, "new-address", WifiP2pDevice.AVAILABLE, true))
        controller.connect(selected)
        assertNull(radio.invited)
        assertTrue(controller.message.contains("disappeared"))
        assertTrue(radio.scanning)
        assertEquals("new-address", controller.peers.single().address)
    }

    @Test fun expiredScanCannotInviteFromAnOldDialog() {
        radio.available = listOf(peer)
        controller.scan()
        val selected = controller.peers.single()
        now += 46000
        changed()
        assertTrue(controller.peers.isEmpty())
        assertEquals(1, radio.stopCalls)
        controller.connect(selected)
        assertNull(radio.invited)
        assertTrue(controller.message.contains("expired"))
    }

    @Test fun androidRejectionKeepsTheScanAvailableForRetry() {
        radio.available = listOf(peer)
        controller.scan()
        radio.reject = true
        controller.connect(peer)
        assertTrue(controller.message.contains("P2P 0"))
        assertTrue(radio.scanning)
        assertTrue(controller.details.isEmpty())
        radio.reject = false
        controller.connect(controller.peers.single())
        assertSame(peer, radio.invited)
        assertEquals(0, radio.stopCalls)
    }

    @Test fun autonomousCreationStillStopsDiscovery() {
        controller.scan()
        controller.create()
        assertTrue(radio.created)
        assertEquals(1, radio.stopCalls)
        assertFalse(radio.scanning)
    }

    @Test fun existingGroupIsNeverReplacedOrRemovedImplicitly() {
        radio.group = group()
        controller.create()
        assertFalse(radio.created)
        assertFalse(radio.removed)
        controller.close()
        assertFalse(radio.removed)
    }

    @Test fun explicitDisconnectReturnsToLan() {
        radio.group = group()
        controller.refresh()
        controller.disconnect()
        assertTrue(radio.removed)
        assertEquals(listOf(address, null), requests)
    }

    @Test fun cancelWhileNegotiatingDoesNotRemoveAGroup() {
        radio.available = listOf(peer)
        controller.scan()
        controller.connect(peer)
        controller.disconnect()
        assertTrue(radio.cancelled)
        assertFalse(radio.removed)
    }

    @Test fun disconnectAndLateChannelLossDoNotClearNewConnection() {
        radio.group = group()
        controller.refresh()
        val stale = lost
        lost()
        assertNull(controller.preferredLink)
        controller.refresh()
        stale()
        assertEquals(address, controller.preferredLink)
        assertEquals(2, opened)
    }

    @Test fun revokedPermissionAndMissingGroupDoNotReportSuccess() {
        radio.denied = true
        controller.create()
        assertTrue(controller.message.contains("Access denied"))
        radio.denied = false
        controller.create()
        now += 31000
        changed()
        assertTrue(controller.message.contains("timeout"))
        assertTrue(requests.isEmpty())
    }

    private class FakeRadio : P2pRadio {
        var group: Group? = null
        var available = emptyList<Peer>()
        var invited: Peer? = null
        var created = false
        var scanning = false
        var stopCalls = 0
        var reject = false
        var cancelled = false
        var removed = false
        var denied = false
        override suspend fun group(): Group? {
            if (denied) throw SecurityException()
            return group
        }
        override suspend fun peers() = available
        override suspend fun scan() { scanning = true }
        override suspend fun create() { created = true }
        override suspend fun connect(peer: Peer) {
            if (reject || peer !in available) throw DirectError("P2P 0")
            invited = peer
            scanning = false // Android CONNECT stops peer discovery.
        }
        override suspend fun remove() { removed = true; group = null }
        override suspend fun cancel() { cancelled = true }
        override fun stopScan() {
            stopCalls++
            scanning = false
            available = emptyList() // Simulate a supplicant flush on explicit STOP_DISCOVERY.
        }
        override fun close() = Unit
    }
}
