package top.jast.miracastreceiver.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import android.widget.Toast
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import top.jast.miracastreceiver.R
import top.jast.miracastreceiver.mtp.MtpBridge
import top.jast.miracastreceiver.mtp.usbFailure
import top.jast.miracastreceiver.ui.MtpActivity
import top.jast.miracastreceiver.util.AppSettings
import top.jast.miracastreceiver.util.Diagnostics

/** Started independently from the casting service. Binding for status alone never opens USB. */
class UsbFtpService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val bridge by lazy { MtpBridge(applicationContext) }
    private var observer: Job? = null
    private var lastAddress = ""

    internal inner class Controls : Binder() {
        val usb get() = bridge
        fun stop() = disable()
    }

    override fun onBind(intent: Intent): Binder = Controls()

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= 26) {
            val channel = NotificationChannel(CHANNEL, getString(R.string.usb_files),
                NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val auto = AppSettings.usbAutoStart(this) == true
        val manual = intent?.action == MANUAL
        if (intent?.action == STOP) {
            disable()
            return START_NOT_STICKY
        }
        // A stale boot intent or an OS restart must not revive disabled sharing.
        if (!manual && !auto) {
            if (observer == null) stopSelfResult(startId)
            return START_NOT_STICKY
        }
        try {
            val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0
            ServiceCompat.startForeground(this, ID, notification(auto), type)
        } catch (e: Exception) {
            Diagnostics.usb(this, "Foreground service blocked • ${usbFailure(e)}", failure = true)
            stopSelfResult(startId)
            return START_NOT_STICKY
        }
        observer?.cancel()
        bridge.start(auto, manual)
        observer = scope.launch {
            bridge.state.collect { state ->
                if (!auto && !state.scanning && state.address.isEmpty()) {
                    if (stopSelfResult(startId)) {
                        ServiceCompat.stopForeground(this@UsbFtpService, ServiceCompat.STOP_FOREGROUND_REMOVE)
                    }
                    return@collect
                }
                if (state.address.isNotEmpty() && lastAddress != state.address) {
                    Toast.makeText(applicationContext, state.address, Toast.LENGTH_LONG).show()
                }
                lastAddress = state.address
            }
        }
        return if (auto) START_STICKY else START_NOT_STICKY
    }

    private fun disable() {
        AppSettings.setUsbAutoStart(this, false)
        observer?.cancel()
        observer = null
        lastAddress = ""
        bridge.stop()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun notification(auto: Boolean): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val open = PendingIntent.getActivity(this, 0,
            Intent(this, MtpActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), flags)
        val stop = PendingIntent.getService(this, 1, Intent(this, UsbFtpService::class.java).setAction(STOP), flags)
        val stopLabel = if (auto) R.string.usb_disable else R.string.usb_stop
        return NotificationCompat.Builder(this, CHANNEL)
            .setContentTitle(getString(R.string.usb_files))
            .setContentText(getString(if (auto) R.string.usb_auto_help else R.string.usb_warning))
            .setSmallIcon(R.drawable.ic_stat_miracast)
            .setContentIntent(open)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .addAction(android.R.drawable.ic_media_pause, getString(stopLabel), stop)
            .build()
    }

    override fun onDestroy() {
        scope.cancel()
        bridge.close()
        super.onDestroy()
    }

    companion object {
        private const val ID = 1002
        private const val CHANNEL = "usb_ftp"
        private const val MANUAL = "usb.scan"
        private const val STOP = "usb.stop"

        fun request(context: Context, manual: Boolean = false): Boolean {
            if (!manual && AppSettings.usbAutoStart(context) != true) return false
            return try {
                val intent = Intent(context, UsbFtpService::class.java)
                if (manual) intent.action = MANUAL
                ContextCompat.startForegroundService(context, intent)
                true
            } catch (e: Exception) {
                Diagnostics.usb(context, "Service start blocked • ${usbFailure(e)}", failure = true)
                false
            }
        }
    }
}
