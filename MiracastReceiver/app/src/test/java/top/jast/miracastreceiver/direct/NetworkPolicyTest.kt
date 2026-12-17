package top.jast.miracastreceiver.direct

import android.Manifest.permission.*
import org.junit.Assert.*
import org.junit.Test
import top.jast.miracastreceiver.util.crashFrames
import java.io.File
import javax.xml.parsers.DocumentBuilderFactory

class NetworkPolicyTest {
    private val lan = Link("wlan0", "192.168.1.25", 24)
    private val direct = Link("p2p0", "192.168.49.1", 24)

    @Test fun interfaceLookupCannotSubstituteTheLanOrPeerAddress() {
        val both = listOf(lan, direct)
        assertEquals(direct, groupLink(both, "p2p0", true, direct.ip))
        assertEquals(direct, groupLink(both, null, true, direct.ip))
        assertNull(groupLink(listOf(lan), "p2p0", false, direct.ip))
        assertNull(groupLink(both, "p2p0", true, "192.168.49.99"))
        assertEquals(direct, groupLink(both, "p2p0", false, "192.168.49.99"))
    }

    @Test fun ambiguousHotspotLinksAreNotForced() {
        val ap = Link("ap0", "192.168.52.1", 24)
        assertEquals(ap, hotspotLink(listOf(lan), listOf(lan, ap)))
        assertNull(hotspotLink(listOf(lan), listOf(lan)))
        assertNull(hotspotLink(emptyList(), listOf(lan, ap)))
        assertNull(hotspotLink(emptyList(), listOf(direct)))
    }

    @Test fun nearbyAndLocationAreSeparatePermissionsOnAndroid14() {
        assertEquals(listOf(NEARBY_WIFI_DEVICES), requiredPermissions(34, false) { false })
        val location = listOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION)
        assertEquals(location, requiredPermissions(34, true) { it != ACCESS_FINE_LOCATION })
        assertEquals(location, requiredPermissions(31, false) { false })
        assertTrue(requiredPermissions(34, true) { true }.isEmpty())
    }

    @Test fun crashFramesIncludeCausesButNeverExceptionMessages() {
        val report = crashFrames(IllegalStateException("test-secret", SecurityException("test-pin")))
        assertTrue(report.contains("SecurityException"))
        assertTrue(report.contains("NetworkPolicyTest"))
        assertFalse(report.contains("test-secret"))
        assertFalse(report.contains("test-pin"))
    }

    @Test fun everyLauncherLayoutProvidesTheSameRequiredViews() {
        val layouts = File("src/main/res").walk().filter { it.name == "activity_main.xml" }.toList()
        assertTrue(layouts.isNotEmpty())
        val builder = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val required = setOf("open_direct", "open_mtp", "tv_castplus_status", "tv_status", "startup_progress",
            "button_settings", "tv_device_name", "tv_device_ip")
        layouts.forEach { layout ->
            val elements = builder.parse(layout).getElementsByTagName("*")
            val ids = (0 until elements.length).mapNotNull {
                elements.item(it).attributes.getNamedItem("android:id")?.nodeValue?.substringAfter('/')
            }
            assertTrue("$layout missing ${required - ids.toSet()}", ids.containsAll(required))
        }
    }
}
