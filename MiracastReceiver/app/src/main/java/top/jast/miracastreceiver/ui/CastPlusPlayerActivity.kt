package top.jast.miracastreceiver.ui

import android.os.Bundle
import android.os.SystemClock
import android.graphics.SurfaceTexture
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.widget.ImageButton
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import top.jast.miracastreceiver.R
import top.jast.miracastreceiver.castplus.CastPlusReceiver
import top.jast.miracastreceiver.castplus.PlaybackSummary
import top.jast.miracastreceiver.util.Diagnostics
import top.jast.miracastreceiver.util.applyVideoTextureTransform
import top.jast.miracastreceiver.util.AppSettings
import android.content.Intent
import kotlinx.coroutines.launch
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import java.util.Locale

/** Cast+ owns this Surface; legacy mirrors and ExoPlayer cannot replace its output. */
class CastPlusPlayerActivity : AppCompatActivity(), TextureView.SurfaceTextureListener {
    companion object {
        private const val ROTATE_BUTTON_HIDE_DELAY_MS = 4_000L
        private val ROTATE_REVEAL_KEYS = setOf(
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN
        )
    }
    private var token: String? = null
    private var receiver: CastPlusReceiver? = null
    private lateinit var textureView: TextureView
    private var surface: Surface? = null
    private lateinit var root: FrameLayout
    private var width = 0
    private var height = 0
    private var rotationDegrees = 0
    private lateinit var rotateButton: ImageButton
    private var rotateButtonHideJob: Job? = null
    private val showStats = MutableStateFlow(false)
    private val surfaceReady = MutableStateFlow(false)
    private var meter: PlaybackSummary? = null
    private val rate = MutableStateFlow<Double?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        rotationDegrees = savedInstanceState?.getInt("castplus_rotation") ?: AppSettings.getCastPlusRotation(this)
        showStats.value = savedInstanceState?.getBoolean("castplus_stats") ?: AppSettings.castPlusVideo(this).showStats
        token = intent.getStringExtra(CastPlusReceiver.TOKEN)
        receiver = CastPlusReceiver.current
        if (token == null || receiver?.state?.value?.session != token) { finish(); return }
        val owner = intent.getLongExtra(top.jast.miracastreceiver.service.PlaybackSessions.EXTRA_SESSION, -1L)
        if (!top.jast.miracastreceiver.service.PlaybackSessions.bind(owner) { finish() }) { finish(); return }
        root = FrameLayout(this).apply { setBackgroundColor(android.graphics.Color.BLACK) }
        textureView = TextureView(this).apply { surfaceTextureListener = this@CastPlusPlayerActivity }
        root.addView(textureView, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER))
        val status = TextView(this).apply {
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(0x88000000.toInt())
            setPadding(24, 12, 24, 12)
            text = getString(R.string.castplus_connecting)
        }
        root.addView(status, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        val stats = TextView(this).apply {
            visibility = View.GONE
            setTextColor(android.graphics.Color.WHITE)
            setBackgroundColor(0xCC0B0F19.toInt())
            textSize = 16f
            val padding = (10 * resources.displayMetrics.density).toInt()
            setPadding(padding, padding, padding, padding)
            layoutParams = FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply {
                marginStart = 2 * padding
                topMargin = 2 * padding
            }
        }
        root.addView(stats)
        layoutInflater.inflate(R.layout.rotate_overlay_button, root, true)
        rotateButton = root.findViewById(R.id.btn_rotate_overlay)
        rotateButton.setOnClickListener {
                rotationDegrees = (rotationDegrees + 90) % 360
                AppSettings.setCastPlusRotation(this@CastPlusPlayerActivity, rotationDegrees)
                val updated = receiver?.updateVideoCapability() == true
                Toast.makeText(this@CastPlusPlayerActivity,
                    if (updated) R.string.castplus_resolution_reconnect else R.string.castplus_resolution_failed,
                    Toast.LENGTH_LONG).show()
                fitSurface()
                showRotateButton(focus = false)
        }
        setContentView(root)
        root.addOnLayoutChangeListener { _, l, t, r, b, oldL, oldT, oldR, oldB ->
            if (r - l != oldR - oldL || b - t != oldB - oldT) fitSurface()
        }
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = exit()
        })
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { measurePlayback() }
                launch { monitorStats(stats) }
                receiver!!.state.collect { state ->
                    if (state.session != token) { finish(); return@collect }
                    width = state.width; height = state.height
                    fitSurface()
                    status.visibility = if (state.status == CastPlusReceiver.Status.PLAYING)
                        android.view.View.GONE else android.view.View.VISIBLE
                }
            }
        }
    }

    // Changing the overlay or stream size must not reset the sampling window.
    private suspend fun measurePlayback() {
        val session = receiver!!.playbackSummary ?: return
        combine(receiver!!.state, surfaceReady) { state, ready ->
            ready && state.session == token && state.status == CastPlusReceiver.Status.PLAYING
        }.distinctUntilChanged().collectLatest { playing ->
            if (!playing) return@collectLatest
            var lastSave = SystemClock.elapsedRealtime()
            val hz = root.display?.refreshRate ?: 0f
            session.resume(lastSave)
            meter = session
            try {
                while (true) {
                    delay(1000)
                    val now = SystemClock.elapsedRealtime()
                    rate.value = session.sample(now)
                    if (now - lastSave >= 10_000) {
                        Diagnostics.savePlayback(applicationContext, session.report(now, hz))
                        lastSave = now
                    }
                }
            } finally {
                meter = null
                rate.value = null
                val now = SystemClock.elapsedRealtime()
                session.pause(now)
                Diagnostics.savePlayback(applicationContext, session.report(now, hz))
            }
        }
    }

    private suspend fun monitorStats(view: TextView) {
        combine(receiver!!.state, showStats, surfaceReady, rate) { state, enabled, ready, fps ->
            if (!enabled || !ready || state.session != token || state.status != CastPlusReceiver.Status.PLAYING)
                return@combine null
            val size = if (state.width > 0 && state.height > 0) "${state.width} × ${state.height}"
                else getString(R.string.castplus_stream_pending)
            val rendered = fps?.let { String.format(Locale.US, "%.1f", it) } ?: "—"
            getString(R.string.castplus_live, size, rendered, state.requestedVideo.ifBlank { "—" })
        }.distinctUntilChanged().collect { value ->
            view.visibility = if (value == null) View.GONE else View.VISIBLE
            if (value != null) view.text = value
        }
    }

    private fun showRotateButton(focus: Boolean) {
        if (!::rotateButton.isInitialized) return
        rotateButton.visibility = View.VISIBLE
        if (focus) rotateButton.requestFocus()
        rotateButtonHideJob?.cancel()
        rotateButtonHideJob = lifecycleScope.launch {
            delay(ROTATE_BUTTON_HIDE_DELAY_MS)
            rotateButton.visibility = View.GONE
        }
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) showRotateButton(focus = false)
        return super.dispatchTouchEvent(event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT || event.keyCode == KeyEvent.KEYCODE_INFO) {
            if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) showStats.value = !showStats.value
            return true
        }
        if (::rotateButton.isInitialized && event.action == KeyEvent.ACTION_DOWN &&
            event.keyCode in ROTATE_REVEAL_KEYS) {
            val alreadyFocused = rotateButton.visibility == View.VISIBLE && rotateButton.isFocused
            showRotateButton(focus = true)
            if (!alreadyFocused) return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun fitSurface() {
        if (width > 0 && height > 0) textureView.surfaceTexture?.setDefaultBufferSize(width, height)
        applyVideoTextureTransform(textureView, width, height, rotationDegrees)
    }

    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) {
        surface?.release()
        surface = Surface(texture)
        surfaceReady.value = true
        fitSurface()
        token?.let { receiver?.setSurface(it, surface) }
    }
    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = fitSurface()
    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
        meter?.frame(SystemClock.elapsedRealtime())
    }
    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean {
        surfaceReady.value = false
        token?.let { receiver?.setSurface(it, null) }
        surface?.release()
        surface = null
        return true
    }
    override fun onSaveInstanceState(outState: Bundle) {
        outState.putInt("castplus_rotation", rotationDegrees)
        outState.putBoolean("castplus_stats", showStats.value)
        super.onSaveInstanceState(outState)
    }
    override fun onStart() {
        super.onStart()
        if (receiver?.state?.value?.session == token && token != null) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            receiver?.setVisible(token!!, true)
            showRotateButton(focus = false)
        }
    }
    override fun onStop() {
        rotateButtonHideJob?.cancel()
        if (::rotateButton.isInitialized) rotateButton.visibility = View.GONE
        token?.let { receiver?.setVisible(it, false) }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        super.onStop()
    }
    override fun onDestroy() {
        token?.let { id ->
            receiver?.setSurface(id, null)
            if (isFinishing && receiver?.state?.value?.session == id) receiver?.end(id)
        }
        surface?.release()
        surface = null
        super.onDestroy()
    }
    private fun exit() {
        token?.let { receiver?.end(it) }
        if (AppSettings.isReturnToAppAfterCast(this)) {
            startActivity(Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP))
            finish()
        } else finishAffinity()
    }
}
