package top.jast.miracastreceiver.ui

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.text.format.Formatter
import android.view.WindowManager
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.*
import top.jast.miracastreceiver.R
import top.jast.miracastreceiver.databinding.ActivityMtpBinding
import top.jast.miracastreceiver.mtp.*
import top.jast.miracastreceiver.service.CastReceiverService
import top.jast.miracastreceiver.util.Diagnostics

class MtpActivity : AppCompatActivity() {
    private lateinit var views: ActivityMtpBinding
    private var bound = false
    private var bridge: MtpBridge? = null
    private var watch: Job? = null
    private var task: Job? = null
    private var picker: AlertDialog? = null
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val usb = (binder as CastReceiverService.Controls).usb
            bridge = usb
            watch?.cancel()
            watch = lifecycleScope.launch { usb.state.collect { render(it) } }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            disconnect()
            render(BridgeStatus(message = "Receiver service unavailable • Reopen USB files"))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        views = ActivityMtpBinding.inflate(layoutInflater)
        setContentView(views.root)
        views.start.setOnClickListener {
            if (task?.isActive != true) bridge?.start()
        }
        views.stop.setOnClickListener {
            cancelTest()
            bridge?.stop()
            views.result.setText(R.string.usb_help)
        }
        views.test.setOnClickListener {
            val usb = bridge ?: return@setOnClickListener
            when {
                task?.isActive == true -> cancelTest()
                usb.port == null -> views.result.text = "Start FTP before choosing a test file."
                else -> browse(listOf(usb.root))
            }
        }
        views.start.requestFocus()
    }

    override fun onStart() {
        super.onStart()
        bound = bindService(Intent(this, CastReceiverService::class.java), connection, Context.BIND_AUTO_CREATE)
        if (!bound) render(BridgeStatus(message = "Receiver service unavailable"))
    }

    override fun onStop() {
        disconnect()
        if (bound) unbindService(connection)
        bound = false
        super.onStop()
    }

    private fun disconnect() {
        watch?.cancel()
        bridge = null
        cancelTest()
    }

    private fun render(state: BridgeStatus) {
        views.address.text = state.address.ifEmpty { "FTP off" }
        views.status.text = state.message
        views.devices.text = state.devices.joinToString("\n")
        views.start.alpha = if (state.scanning) 0.6f else 1f
        views.start.setText(if (state.address.isEmpty()) R.string.usb_start else R.string.usb_scan)
        if (state.address.isEmpty()) cancelTest()
    }

    private fun cancelTest() {
        picker?.dismiss()
        picker = null
        if (task?.isActive == true) {
            task?.cancel()
            views.result.setText(R.string.usb_help)
            views.test.setText(R.string.usb_test)
        }
    }

    private fun work(block: suspend () -> Unit) {
        views.test.setText(R.string.usb_cancel)
        task = lifecycleScope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = usbFailure(e)
                if (isActive) {
                    views.result.text = error
                    Diagnostics.log("USB test • $error")
                }
            } finally {
                if (isActive) views.test.setText(R.string.usb_test)
            }
        }
    }

    private fun browse(stack: List<Directory>) {
        val port = bridge?.port ?: return
        val path = stack.drop(1).joinToString("/") { it.name }
        work {
            views.result.text = "Reading USB folder…"
            val items = runInterruptible(Dispatchers.IO) { stack.last().list() }
            val labels = items.map {
                when (it) {
                    is Directory -> "${it.name}  /"
                    is RemoteFile -> it.name + "   •   " + (it.problem ?: it.size?.let { size ->
                        Formatter.formatShortFileSize(this, size)
                    } ?: "Unknown size")
                }
            }
            views.result.setText(R.string.usb_help)
            val dialog = AlertDialog.Builder(this)
                .setTitle(if (items.isEmpty()) "Empty folder" else "Speed test • /${path.takeLast(52)}")
                .setItems(labels.toTypedArray()) { _, i ->
                    when (val item = items[i]) {
                        is Directory -> browse(stack + item)
                        is RemoteFile -> measure(item, "/$path/${item.name}", port)
                    }
                }
                .setNegativeButton(android.R.string.cancel, null)
            if (stack.size > 1) {
                dialog.setNeutralButton("Up") { _, _ -> browse(stack.dropLast(1)) }
                dialog.setOnCancelListener { browse(stack.dropLast(1)) }
            }
            if (items.isEmpty()) dialog.setMessage("Unlock the tablet. If the folder stays empty, stop and start FTP.")
            picker = dialog.show()
        }
    }

    private fun measure(file: RemoteFile, path: String, port: Int) {
        val size = file.size
        if (size == null || size == 0L || file.problem != null) {
            views.result.text = file.problem ?: "Choose a non-empty file"
            return
        }
        work {
            val owner = currentCoroutineContext()
            val result = runInterruptible(Dispatchers.IO) {
                testSpeed(port, path, size) { progress ->
                    views.result.post { if (owner.isActive) views.result.text = progress }
                }
            }
            views.result.text = result.summary()
            Diagnostics.log("USB FTP test • " + result.summary().replace('\n', ' '))
        }
    }
}
