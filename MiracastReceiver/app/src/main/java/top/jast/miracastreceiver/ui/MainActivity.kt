package top.jast.miracastreceiver.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import android.view.KeyEvent
import androidx.core.app.ActivityCompat
import androidx.lifecycle.lifecycleScope
import top.jast.miracastreceiver.R
import top.jast.miracastreceiver.databinding.ActivityMainBinding
import top.jast.miracastreceiver.direct.missingPermissions
import top.jast.miracastreceiver.util.Diagnostics
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import top.jast.miracastreceiver.discovery.DeviceInfoProvider
import top.jast.miracastreceiver.service.CastReceiverService
import top.jast.miracastreceiver.service.ReceiverStatus
import top.jast.miracastreceiver.castplus.CastPlusReceiver
import top.jast.miracastreceiver.util.AppSettings
import top.jast.miracastreceiver.utils.NetworkUtils
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import timber.log.Timber

/**
 * 主 Activity - 等待投屏连接
 */
class MainActivity : AppCompatActivity() {

    private lateinit var views: ActivityMainBinding
    private val deviceInfoProvider by lazy { DeviceInfoProvider(this) }
    private lateinit var settingsMenu: ReceiverSettingsMenu
    private lateinit var deviceNameDialog: DeviceNameDialog
    private val nameListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == AppSettings.KEY_RECEIVER_NAME) {
            views.tvDeviceName.text = deviceInfoProvider.getDeviceName()
        }
    }

    /** 定位权限弹窗还在时不叠加悬浮窗权限提示，等它有结果再说 */
    private var wifiPermissionPending = false
    private var overlayPromptShown = false

    companion object {
        private const val REQUEST_CODE_PERMISSIONS = 1001
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        views = ActivityMainBinding.inflate(layoutInflater)
        setContentView(views.root)
        initViews()
        AppSettings.observe(this, nameListener)
        if (savedInstanceState == null && AppSettings.isCastPlusEnabled(this)) {
            requestCastPermissions()
        }
        overlayPromptShown = savedInstanceState != null || Diagnostics.hasReport(this)
        startCastService()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    updateStatus()
                    delay(2000)
                }
            }
        }
    }

    private fun requestCastPermissions() {
        val missing = missingPermissions(this, castPlus = true)
        if (missing.isNotEmpty()) {
            wifiPermissionPending = true
            ActivityCompat.requestPermissions(this, missing, REQUEST_CODE_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != REQUEST_CODE_PERMISSIONS) return
        wifiPermissionPending = false
        startCastService()
    }

    override fun onResume() {
        super.onResume()
        views.openDirect.setText(if (Diagnostics.hasReport(this)) R.string.direct_crash else R.string.direct_button)
        if (!wifiPermissionPending && AppSettings.isCastPlusEnabled(this)) promptOverlayPermissionIfNeeded()
    }

    /**
     * 「显示在其他应用上层」权限。
     *
     * Android 10 起系统禁止后台启动 Activity，前台服务也不例外。开机自启或者用户按了
     * 主页键之后，应用不在前台，投屏连上时服务拉起播放页会被系统静默拦截 —— 声音、
     * 解码都在跑，屏幕上却什么都没有。持有这个权限的应用可以豁免该限制。
     */
    private fun promptOverlayPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (overlayPromptShown || Settings.canDrawOverlays(this)) return
        overlayPromptShown = true

        AlertDialog.Builder(this)
            .setTitle(R.string.overlay_permission_title)
            .setMessage(R.string.overlay_permission_message)
            .setPositiveButton(R.string.overlay_permission_open) { _, _ -> openOverlaySettings() }
            .setNegativeButton(R.string.overlay_permission_later, null)
            .show()
    }

    private fun openOverlaySettings() {
        val withPackage = Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            Uri.parse("package:$packageName")
        )
        // 部分电视的设置页不认带包名的 Intent，退回到列表页让用户自己找
        val intents = listOf(withPackage, Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
        for (intent in intents) {
            try {
                startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                Timber.w("Overlay settings not available: ${intent.data}")
            }
        }
        Timber.w("No overlay permission settings page on this device")
        Toast.makeText(
            this,
            getString(R.string.overlay_settings_missing, packageName),
            Toast.LENGTH_LONG
        ).show()
    }

    private fun initViews() {
        views.openMtp.setOnClickListener {
            startActivity(Intent(this, MtpActivity::class.java))
        }
        views.openDirect.setOnClickListener {
            startActivity(Intent(this, DirectActivity::class.java))
        }
        if (Diagnostics.hasReport(this)) {
            views.openDirect.requestFocus()
        }
        val gear = views.buttonSettings
        settingsMenu = ReceiverSettingsMenu(this, gear) { enabled ->
            if (enabled) requestCastPermissions()
            startCastService()
        }
        gear.setOnClickListener { settingsMenu.toggle() }

        // 设置设备名称
        val deviceName = deviceInfoProvider.getDeviceName()
        views.tvDeviceName.text = deviceName
        deviceNameDialog = DeviceNameDialog(this)
        views.tvDeviceName.setOnClickListener { deviceNameDialog.show() }
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        if (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_SETTINGS) {
            settingsMenu.toggle()
            return true
        }
        return super.onKeyUp(keyCode, event)
    }

    private fun startCastService() {
        val intent = Intent(this, CastReceiverService::class.java)
        startService(intent)
        Timber.i("Cast receiver service started")
    }

    private fun updateStatus() {
        val ip = NetworkUtils.getLocalIpAddress(this) ?: getString(R.string.device_ip_fetching)
        views.tvDeviceIp.text = getString(R.string.device_ip, ip)
        val service = ReceiverStatus.service
        val castPlus = CastPlusReceiver.current?.state?.value?.status ?: CastPlusReceiver.Status.OFF
        views.tvCastplusStatus.setText(when (castPlus) {
            CastPlusReceiver.Status.OFF -> R.string.castplus_off
            CastPlusReceiver.Status.UNSUPPORTED -> R.string.castplus_unsupported
            CastPlusReceiver.Status.PERMISSION_REQUIRED -> R.string.castplus_permission
            CastPlusReceiver.Status.STARTING -> R.string.castplus_starting
            CastPlusReceiver.Status.READY -> R.string.castplus_ready
            CastPlusReceiver.Status.PAIRING -> R.string.castplus_pairing
            CastPlusReceiver.Status.CONNECTING -> R.string.castplus_connecting
            CastPlusReceiver.Status.PLAYING -> R.string.castplus_playing
            CastPlusReceiver.Status.PAUSED -> R.string.castplus_paused
            CastPlusReceiver.Status.DISCONNECTING -> R.string.castplus_disconnecting
            CastPlusReceiver.Status.ERROR -> R.string.castplus_error
        })
        views.tvStatus.setText(when (service) {
            ReceiverStatus.Service.STARTING -> R.string.status_service_starting
            ReceiverStatus.Service.WAITING_NETWORK -> R.string.status_waiting_network
            ReceiverStatus.Service.RUNNING -> R.string.status_receiver_running
            ReceiverStatus.Service.STOPPED -> R.string.status_receiver_stopped
        })
        views.startupProgress.visibility = if (service == ReceiverStatus.Service.STARTING ||
            service == ReceiverStatus.Service.WAITING_NETWORK) View.VISIBLE else View.GONE
    }

    override fun onStop() {
        settingsMenu.close()
        deviceNameDialog.close()
        super.onStop()
    }

    override fun onDestroy() {
        AppSettings.unobserve(this, nameListener)
        super.onDestroy()
        Timber.i("MainActivity destroyed")
    }
}
