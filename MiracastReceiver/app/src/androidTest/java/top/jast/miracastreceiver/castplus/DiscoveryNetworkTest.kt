package top.jast.miracastreceiver.castplus

import org.junit.Assert.*
import org.junit.Test

/** The vendor JAR lacks JVM stack maps. Exercise DeviceInfo after D8 conversion on Android. */
class DiscoveryNetworkTest {
    @Test fun sdkReceivesRealInterfaceOnlyForDirectMode() {
        assertNull(discoveryDevice("TV", null).networkPortPriority)
        assertEquals(listOf("p2p0"), discoveryDevice("TV", "p2p0").networkPortPriority)
        assertEquals(listOf("ap1"), discoveryDevice("Renamed TV", "ap1").networkPortPriority)
    }
}
