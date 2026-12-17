package top.jast.miracastreceiver.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.provider.Settings
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import top.jast.miracastreceiver.R
import top.jast.miracastreceiver.castplus.CastPlusReceiver
import top.jast.miracastreceiver.databinding.ActivityDirectBinding
import top.jast.miracastreceiver.direct.DirectController
import top.jast.miracastreceiver.direct.localLinks
import top.jast.miracastreceiver.direct.missingPermissions
import top.jast.miracastreceiver.service.CastReceiverService
import top.jast.miracastreceiver.service.ReceiverStatus
import top.jast.miracastreceiver.util.AppSettings
import top.jast.miracastreceiver.util.Diagnostics

/** Single TV layout. The service owns the radio operations, never the activity or its views. */
class DirectActivity : AppCompatActivity() {
    private lateinit var views: ActivityDirectBinding
    private var controls: CastReceiverService.Controls? = null
    private var bound = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            controls = binder as CastReceiverService.Controls
            render()
        }

        override fun onServiceDisconnected(name: ComponentName) {
            controls = null
        }
    }

    private fun notifyUser(message: String) {
        Diagnostics.log(message)
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }

    private val permission = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (missingPermissions(this, true).isEmpty() && AppSettings.isCastPlusEnabled(this)) controls?.retry()
        notifyUser(if (it.values.all { granted -> granted }) "Granted • Select the action again"
            else "Check Nearby devices and precise Location under App permissions")
    }

    private fun networkAction(block: DirectController.() -> Unit) {
        val network = controls?.network ?: return notifyUser("Receiver service unavailable")
        val missing = missingPermissions(this, false)
        if (missing.isNotEmpty()) permission.launch(missing) else network.block()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        views = ActivityDirectBinding.inflate(layoutInflater)
        setContentView(views.root)
        views.create.setOnClickListener { networkAction { create() } }
        views.video.setOnClickListener { CastPlusVideoDialog().show(supportFragmentManager, "video") }
        views.playback.setOnClickListener { showPlayback() }
        views.refresh.setOnClickListener { networkAction { refresh() } }
        views.scan.setOnClickListener { networkAction { scan() } }
        views.pick.setOnClickListener { choosePeer() }
        views.hotspot.setOnClickListener {
            AlertDialog.Builder(this).setMessage("A local hotspot may disconnect the TV from Wi-Fi. Continue?")
                .setPositiveButton(android.R.string.ok) { _, _ -> networkAction { startHotspot() } }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
        views.disconnect.setOnClickListener {
            AlertDialog.Builder(this).setMessage("Stop the hotspot or disconnect the current system Wi-Fi Direct group?")
                .setPositiveButton(android.R.string.ok) { _, _ -> controls?.network?.disconnect() }
                .setNegativeButton(android.R.string.cancel, null).show()
        }
        views.priority.setOnClickListener { controls?.network?.togglePriority() }
        views.retry.setOnClickListener {
            AppSettings.setCastPlusEnabled(this, true)
            val missing = missingPermissions(this, true)
            if (missing.isEmpty()) controls?.retry() else permission.launch(missing)
        }
        views.logs.setOnClickListener { showLogs() }
        views.settings.setOnClickListener {
            runCatching {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            }.onFailure { notifyUser("Open TV Settings → Apps → Permissions") }
        }
        if (Diagnostics.hasReport(this)) views.logs.requestFocus()
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                while (true) {
                    render()
                    delay(1000)
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        val intent = Intent(this, CastReceiverService::class.java)
        startService(intent)
        bound = bindService(intent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        if (bound) unbindService(connection)
        bound = false
        controls = null
        super.onStop()
    }

    private fun choosePeer() {
        val peers = controls?.network?.peers.orEmpty()
        if (peers.isEmpty()) return notifyUser("No peers • Discover peers with Location enabled")
        AlertDialog.Builder(this).setTitle("Send Wi-Fi Direct invitation")
            .setItems(peers.map { it.name }.toTypedArray()) { _, index ->
                networkAction { connect(peers[index]) }
            }.show()
    }

    private fun render() {
        if (controls != null && ReceiverStatus.service == ReceiverStatus.Service.STOPPED) {
            finish()
            return
        }
        val controller = controls?.network
        val enabled = AppSettings.isCastPlusEnabled(this)
        val state = CastPlusReceiver.current?.state?.value?.status?.name ?: if (enabled)
            ReceiverStatus.service.name else "OFF"
        views.status.text = "Cast+  •  $state"
        views.retry.setText(if (enabled) R.string.network_retry else R.string.network_enable)
        views.priority.setText(if (controller?.preferDirect == true) R.string.network_default else R.string.network_prefer)
        views.pick.text = getString(R.string.network_pick, controller?.peers?.size ?: 0)
        views.message.text = controller?.message ?: "Waiting for receiver service"
        views.credentials.text = controller?.details.orEmpty().ifEmpty { getString(R.string.network_instructions) }
        views.links.text = networkSummary()
        views.events.text = Diagnostics.recent()
    }

    private fun networkSummary(): String = buildString {
        val preferred = controls?.network?.preferredLink?.name ?: "SDK default"
        val wifi = runCatching {
            (applicationContext.getSystemService(WIFI_SERVICE) as? WifiManager)?.isWifiEnabled
        }.getOrNull()
        val p2p = packageManager.hasSystemFeature(PackageManager.FEATURE_WIFI_DIRECT)
        appendLine("Wi-Fi ${wifi ?: "unknown"} • P2P feature $p2p • Priority $preferred")
        appendLine(localLinks().joinToString("   ").ifEmpty { "No local IPv4" })
        val missing = missingPermissions(this@DirectActivity, true)
        if (missing.isNotEmpty()) appendLine("Missing • " + missing.joinToString { it.substringAfterLast('.') })
        if (Build.VERSION.SDK_INT >= 28 && getSystemService(LocationManager::class.java)?.isLocationEnabled == false)
            append("Location off • Peer discovery may require it")
    }.trimEnd()

    private fun showPlayback() {
        lifecycleScope.launch {
            val summary = Diagnostics.lastPlayback(applicationContext)
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
            AlertDialog.Builder(this@DirectActivity)
                .setTitle(R.string.last_playback)
                .setMessage(summary ?: "No playback saved yet. Cast a video, then stop projection.")
                .setPositiveButton(android.R.string.ok, null)
                .apply {
                    if (summary != null) setNeutralButton("Clear") { _, _ ->
                        Diagnostics.clearPlayback(applicationContext)
                    }
                }
                .show()
        }
    }

    private fun showLogs() {
        lifecycleScope.launch {
            val history = withContext(Dispatchers.IO) { Diagnostics.history(applicationContext) }
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@launch
            AlertDialog.Builder(this@DirectActivity)
                .setTitle(R.string.network_logs)
                .setMessage("${Build.MODEL} • ${Build.DISPLAY}\n${networkSummary()}\n\n$history\n\n${Diagnostics.recent()}")
                .setPositiveButton(android.R.string.ok, null)
                .setNeutralButton("Clear saved reports") { _, _ -> Diagnostics.clear(this@DirectActivity) }
                .show()
        }
    }
}
