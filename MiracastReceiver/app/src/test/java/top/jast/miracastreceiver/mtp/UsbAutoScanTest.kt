package top.jast.miracastreceiver.mtp

import java.io.File
import javax.xml.parsers.DocumentBuilderFactory
import org.junit.Assert.*
import org.junit.Test
import org.w3c.dom.Element
import top.jast.miracastreceiver.mtp.UsbAutoScan.Action

class UsbAutoScanTest {
    private val scan = UsbAutoScan()
    private fun decide(at: Long, grant: Boolean = false, auto: Boolean = true, manual: Boolean = false) =
        scan.decide("device", grant, at, auto, manual)

    @Test fun manualModeNeverStartsOnBackgroundPoll() {
        assertEquals(Action.WAIT, decide(0, grant = true, auto = false))
        assertEquals(Action.WAIT, decide(99999, auto = false))
        assertEquals(Action.ASK, decide(100000, auto = false, manual = true))
        assertEquals(Action.WAIT, decide(110000, grant = true, auto = false))
        assertEquals(Action.OPEN, decide(120000, grant = true, auto = false, manual = true))
    }

    @Test fun alreadyGrantedAtBootAndAfterUsbChooser() {
        assertEquals(Action.OPEN, decide(0, grant = true))
        assertEquals(Action.WAIT, scan.decide("second", false, 500, true, false))
        assertEquals(Action.OPEN, scan.decide("second", true, 2500, true, false))
    }

    @Test fun deniedDeviceDoesNotCauseRepeatedPermissionDialogs() {
        assertEquals(Action.WAIT, decide(100))
        assertEquals(Action.WAIT, decide(4099))
        assertEquals(Action.ASK, decide(4100))
        assertEquals(Action.WAIT, decide(3600000))
        assertEquals(Action.ASK, decide(3600000, manual = true))
        assertEquals(Action.OPEN, decide(3600001, grant = true))
    }

    @Test fun unplugResetsOnlyTheRemovedDevice() {
        for (key in listOf("device", "second")) {
            assertEquals(Action.ASK, scan.decide(key, false, 0, true, true))
        }
        scan.retain(setOf("second"))
        assertEquals(Action.WAIT, decide(5000))
        assertEquals(Action.ASK, decide(10000))
        assertEquals(Action.WAIT, scan.decide("second", false, 10000, true, false))
        scan.clear()
        assertEquals(Action.WAIT, decide(11000))
        assertEquals(Action.ASK, decide(16000))
    }

    @Test fun lockedTabletRetriesAfterCappedBackoffAndSupportsManualRetry() {
        var time = 0L
        for (delay in listOf(3000L, 10000L, 30000L, 30000L)) {
            assertEquals(Action.OPEN, decide(time, grant = true))
            scan.failed("device", time)
            time += delay
            assertEquals(Action.WAIT, decide(time - 1, grant = true))
            assertEquals(Action.OPEN, decide(time - 1, grant = true, manual = true))
        }
    }

    @Test fun usbHasItsOwnPrivateConnectedDeviceServiceAndAttachmentEntryPoint() {
        val parser = DocumentBuilderFactory.newInstance().newDocumentBuilder()
        val manifest = parser.parse(File("src/main/AndroidManifest.xml"))
        fun component(tag: String, name: String): Element {
            val nodes = manifest.getElementsByTagName(tag)
            return (0 until nodes.length).map { nodes.item(it) as Element }
                .single { it.getAttribute("android:name") == name }
        }
        fun actions(parent: Element): Set<String> {
            val nodes = parent.getElementsByTagName("action")
            return (0 until nodes.length).map { (nodes.item(it) as Element).getAttribute("android:name") }.toSet()
        }
        val service = component("service", ".service.UsbFtpService")
        assertEquals("false", service.getAttribute("android:exported"))
        assertEquals("connectedDevice", service.getAttribute("android:foregroundServiceType"))
        component("uses-permission", "android.permission.FOREGROUND_SERVICE_CONNECTED_DEVICE")
        component("uses-permission", "android.permission.RECEIVE_BOOT_COMPLETED")
        val boot = actions(component("receiver", ".receiver.BootReceiver"))
        assertTrue("android.intent.action.BOOT_COMPLETED" in boot)
        assertTrue("android.intent.action.MY_PACKAGE_REPLACED" in boot)
        val attach = component("activity", ".ui.UsbAttachActivity")
        val action = "android.hardware.usb.action.USB_DEVICE_ATTACHED"
        assertEquals(setOf(action), actions(attach))
        val filter = attach.getElementsByTagName("meta-data").item(0) as Element
        assertEquals(action, filter.getAttribute("android:name"))
        assertEquals("@xml/mtp_devices", filter.getAttribute("android:resource"))
        assertFalse(action in actions(component("activity", ".ui.MainActivity")))
        val devices = parser.parse(File("src/main/res/xml/mtp_devices.xml")).getElementsByTagName("usb-device")
        assertTrue(devices.length >= 1)
        for (i in 0 until devices.length) {
            val e = devices.item(i) as Element
            fun number(key: String) = e.getAttribute(key).toInt()
            assertTrue(isMtpInterface(number("class"), number("subclass"), number("protocol"), "MTP"))
        }
    }
}
