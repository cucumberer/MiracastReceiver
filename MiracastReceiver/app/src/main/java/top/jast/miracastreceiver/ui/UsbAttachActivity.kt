package top.jast.miracastreceiver.ui

import android.content.Context
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.IntentCompat
import top.jast.miracastreceiver.R
import top.jast.miracastreceiver.mtp.mtpPort
import top.jast.miracastreceiver.service.UsbFtpService
import top.jast.miracastreceiver.util.AppSettings

/** Android dispatches USB attachment to an activity, not a manifest broadcast receiver.
 * A remembered USB association can start the service without opening the Cast+ launcher. */
class UsbAttachActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (!runCatching { validAttachment() }.getOrDefault(false)) return finish()
        when (AppSettings.usbAutoStart(this)) {
            true -> {
                UsbFtpService.request(this)
                finish()
            }
            false -> finish()
            null -> confirmUsbAutoStart { finish() }
        }
    }

    private fun validAttachment(): Boolean {
        if (intent.action != UsbManager.ACTION_USB_DEVICE_ATTACHED) return false
        val supplied = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            ?: return false
        val manager = getSystemService(Context.USB_SERVICE) as? UsbManager ?: return false
        // This is an exported entry point. Never trust a grant or interface from the intent.
        val actual = manager.deviceList[supplied.deviceName] ?: return false
        return actual.mtpPort() != null && manager.hasPermission(actual)
    }
}

internal fun AppCompatActivity.confirmUsbAutoStart(done: () -> Unit) {
    AlertDialog.Builder(this)
        .setTitle(R.string.usb_files)
        .setMessage(getString(R.string.usb_auto_help) + "\n\n" + getString(R.string.usb_warning))
        .setPositiveButton(R.string.usb_enable) { _, _ ->
            AppSettings.setUsbAutoStart(this, true)
            if (!UsbFtpService.request(this)) {
                Toast.makeText(this, R.string.usb_start_blocked, Toast.LENGTH_LONG).show()
            }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .setOnDismissListener { done() }
        .show()
}
