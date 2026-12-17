package top.jast.miracastreceiver.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.ServiceInfo
import android.os.Binder
import android.os.Build
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import top.jast.miracastreceiver.R
import top.jast.miracastreceiver.castplus.CastPlusReceiver
import top.jast.miracastreceiver.castplus.CastPlusReceiver.Status
import top.jast.miracastreceiver.direct.DirectController
import top.jast.miracastreceiver.direct.Link
import top.jast.miracastreceiver.mtp.MtpBridge
import top.jast.miracastreceiver.discovery.DeviceInfoProvider
import top.jast.miracastreceiver.util.AppLanguage
import top.jast.miracastreceiver.util.AppSettings
import top.jast.miracastreceiver.util.Diagnostics
import top.jast.miracastreceiver.utils.NetworkUtils

/** Cast+ is the sole receiver. Public Wi-Fi Direct is an optional transport, never a WFD sink. */
class CastReceiverService : Service() {
    companion object {
        const val EXTRA_FROM_BOOT = "from_boot"
        private const val ACTION_STOP_CAST = "top.jast.miracastreceiver.STOP_CAST"
        private const val NOTIFICATION_ID = 1001
        private const val CHANNEL_ID = "cast_receiver_service"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var receiver: CastPlusReceiver
    private var update: Job? = null
    private var stopping = false
    private var requested: Link? = null
    private var applied: Link? = null
    private val direct = DirectController(this) { link ->
        requested = link
        reconcile()
    }
    private val nameListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppSettings.KEY_RECEIVER_NAME && !stopping) {
            receiver.updateDisplayName(DeviceInfoProvider(this).getDeviceName())
        }
    }

    private val usbBridge = lazy { MtpBridge(applicationContext) }

    internal inner class Controls : Binder() {
        val usb get() = usbBridge.value
        val network get() = direct
        fun retry() = reconcile(force = true)
    }

    override fun onBind(intent: Intent): Binder = Controls()

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppLanguage.wrap(newBase))
    }

    override fun onCreate() {
        super.onCreate()
        ReceiverStatus.service = ReceiverStatus.Service.STARTING
        receiver = CastPlusReceiver(this) { direct.groupFrequencyMHz }
        AppSettings.observe(this, nameListener)
        createNotificationChannel()
        scope.launch {
            var last: Status? = null
            receiver.state.collect { state ->
                if (state.status != last) Diagnostics.log("Cast+ • ${state.status}")
                last = state.status
            }
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_CAST) {
            stopping = true
            update?.cancel()
            PlaybackSessions.stop()
            receiver.stop()
            direct.close()
            if (usbBridge.isInitialized()) usbBridge.value.stop()
            ReceiverStatus.service = ReceiverStatus.Service.STOPPED
            stopSelf()
            return START_NOT_STICKY
        }
        // Android 15+ does not allow starting mediaPlayback from BOOT_COMPLETED.
        val type = if (intent?.getBooleanExtra(EXTRA_FROM_BOOT, false) == true)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        else ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
        ServiceCompat.startForeground(this, NOTIFICATION_ID, createNotification(), type)
        reconcile()
        return START_STICKY
    }

    private fun reconcile(force: Boolean = false) {
        if (stopping) return
        update?.cancel()
        update = scope.launch {
            if (!AppSettings.isCastPlusEnabled(this@CastReceiverService)) {
                receiver.stop()
                applied = null
                ReceiverStatus.service = ReceiverStatus.Service.RUNNING
                return@launch
            }
            // Rebinding tears down authentication and playback. Defer until the sender leaves.
            receiver.state.first { it.status !in activeSession }
            if (force || requested != applied) {
                Diagnostics.log("Rebinding Cast+ • ${requested ?: "SDK default"}")
                receiver.stop()
                delay(800)
            }
            // Boot and routerless groups can have an interface before Android has a default route.
            var attempts = 0
            while (requested == null && NetworkUtils.getLocalIpAddress(this@CastReceiverService) == null &&
                attempts++ < 60) {
                ReceiverStatus.service = ReceiverStatus.Service.WAITING_NETWORK
                delay(5000)
            }
            applied = requested
            receiver.start(applied?.name)
            ReceiverStatus.service = ReceiverStatus.Service.RUNNING
        }
    }

    private val activeSession = setOf(Status.PAIRING, Status.CONNECTING, Status.PLAYING,
        Status.PAUSED, Status.DISCONNECTING)

    override fun onDestroy() {
        stopping = true
        AppSettings.unobserve(this, nameListener)
        scope.cancel()
        if (usbBridge.isInitialized()) usbBridge.value.close()
        direct.close()
        receiver.stop()
        ReceiverStatus.service = ReceiverStatus.Service.STOPPED
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                // 渠道已存在时再次创建只会更新名称和描述，切换系统语言后重启服务即可跟着变
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notification_channel_description)
                setShowBadge(false)
            }

            val notificationManager = getSystemService(NotificationManager::class.java)
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun createNotification(): Notification {
        val openApp = PendingIntent.getActivity(
            this, 0, Intent(this, top.jast.miracastreceiver.ui.MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopCast = PendingIntent.getService(
            this, 1, Intent(this, CastReceiverService::class.java).setAction(ACTION_STOP_CAST),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(getString(R.string.castplus_notification))
            .setSmallIcon(R.drawable.ic_stat_miracast)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOngoing(true)
            .setContentIntent(openApp)
            .addAction(android.R.drawable.ic_media_pause, getString(R.string.notification_stop_cast), stopCast)
            .build()
    }
}
