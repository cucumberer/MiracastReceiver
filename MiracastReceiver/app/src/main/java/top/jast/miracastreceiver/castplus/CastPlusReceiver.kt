package top.jast.miracastreceiver.castplus

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Surface
import androidx.core.content.ContextCompat
import com.huawei.castpluskit.*
import top.jast.miracastreceiver.MiracastApp
import top.jast.miracastreceiver.discovery.DeviceInfoProvider
import top.jast.miracastreceiver.ui.CastPlusPlayerActivity
import top.jast.miracastreceiver.ui.ConnectActivity
import top.jast.miracastreceiver.util.AppSettings
import top.jast.miracastreceiver.util.Diagnostics
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import timber.log.Timber
import java.util.UUID
import top.jast.miracastreceiver.service.PlaybackSessions
import top.jast.miracastreceiver.service.PlaybackSessionManager.Source

internal fun CastPlusVideoProfile.toCapability() =
    HiSightCapability(screenWidth, screenHeight, videoWidth, videoHeight).apply {
        videoFps = fps
        videoBitrate = bitrate
        setIsSupportRemoteCtrl(false)
    }

/** Main-thread adapter to the unmodified Huawei SDK. SDK callbacks never log PINs or device IDs. */
class CastPlusReceiver(private val context: Context, private val groupMHz: () -> Int? = { null }) {
    enum class Status { OFF, UNSUPPORTED, PERMISSION_REQUIRED, STARTING, READY, PAIRING,
        CONNECTING, PLAYING, PAUSED, DISCONNECTING, ERROR }
    data class Request(val token: String, val name: String, val pin: String, val accepted: Boolean = false)
    data class State(val status: Status = Status.OFF, val session: String? = null,
        val name: String = "", val request: Request? = null, val width: Int = 0, val height: Int = 0,
        val requestedVideo: String = "")
    companion object {
        const val TOKEN = "castplus_session"
        @Volatile var current: CastPlusReceiver? = null
            private set
    }
    private val mutableState = MutableStateFlow(State())
    val state = mutableState.asStateFlow()
    private val handler = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val gate = CastPlusPlaybackGate()
    private var epoch = 0
    private var enabled = false
    private var initializing: Job? = null
    private var client: PlayerClient? = null
    private var listener: IEventListener? = null
    private var device: ProjectionDevice? = null
    private var pendingDevice: ProjectionDevice? = null
    private var surface: Surface? = null
    private var closing = false
    private var playbackSessionId: Long? = null
    private var displayProfile: CastPlusVideoProfile? = null
    private var fallbackFromFps: Int? = null
    internal var playbackSummary: PlaybackSummary? = null
        private set

    /** Updates the SDK's capability cache for the next connection; does not tear down playback. */
    fun updateVideoCapability(): Boolean {
        if (!enabled || client == null) return false
        val settings = AppSettings.castPlusVideo(context)
        val capabilities = CastPlusVideoCapabilities(context)
        var rejected = false
        val profile = declareVideoProfile(settings, capabilities::profile) { candidate ->
            if (candidate == displayProfile) return@declareVideoProfile true
            val accepted = call { client?.setCapability(candidate.toCapability()) } == true
            if (!accepted) {
                Diagnostics.log("SDK rejected video • ${candidate.description}")
                rejected = true
            }
            accepted
        } ?: return false
        if (rejected || profile != displayProfile) {
            if (settings.fps != profile.fps && !rejected) {
                Diagnostics.log("Decoder did not report 60 FPS at this size • Using 30 FPS")
            }
            val label = if (rejected) "Fallback request" else "Video request"
            Diagnostics.log("$label • ${profile.description}")
        }
        displayProfile = profile
        fallbackFromFps = settings.fps.takeIf { it != profile.fps }
        return true
    }

    private var preferredInterface: String? = null

    private fun discoveryInfo(name: String): DeviceInfo {
        val preferred = preferredInterface ?: return discoveryDevice(name, null)
        // Only the in-process PlayerSinkService is known to support the bundled DeviceInfo
        // directly. Do not send a custom parcel list to a different kit framework version.
        val externalKit = try {
            context.packageManager.getPackageInfo("com.huawei.hms.kitframework", 0)
            true
        } catch (_: PackageManager.NameNotFoundException) { false }
        if (externalKit) {
            Diagnostics.log("Huawei kit present • leaving network priority to SDK")
            return discoveryDevice(name, null)
        }
        Diagnostics.log("SDK interface requested • $preferred")
        return discoveryDevice(name, preferred)
    }

    fun start(networkInterface: String? = preferredInterface) {
        current = this
        if (enabled && state.value.status !in setOf(Status.ERROR, Status.PERMISSION_REQUIRED)) return
        stop()
        current = this
        preferredInterface = networkInterface
        enabled = true
        if (Build.VERSION.SDK_INT < 23 || Build.SUPPORTED_ABIS.none { it in setOf("armeabi-v7a", "arm64-v8a") }) {
            mutableState.value = State(Status.UNSUPPORTED); return
        }
        if ((context.applicationContext as? MiracastApp)?.networkCompatReady == false) {
            fail("Cast+ requires the network compatibility library")
            return
        }
        val permissions = mutableListOf(Manifest.permission.ACCESS_FINE_LOCATION)
        if (Build.VERSION.SDK_INT >= 33) permissions += Manifest.permission.NEARBY_WIFI_DEVICES
        if (permissions.any { ContextCompat.checkSelfPermission(context, it) != PackageManager.PERMISSION_GRANTED }) {
            mutableState.value = State(Status.PERMISSION_REQUIRED); return
        }
        val generation = ++epoch
        mutableState.value = State(Status.STARTING)
        initializing = scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    listOf("securec", "HwKeystoreSDK", "HwDeviceAuthSDK", "ConnectAuthNative",
                        "nstackx_util", "nstackx_dmsg", "nstackx_ctrl", "nf_onehop",
                        "near_field_onehop_jni", "jniFtSocketSink", "native_codec_jni")
                        .forEach(System::loadLibrary)
                }
                if (enabled && generation == epoch) bind(generation)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { fail("Cast+ initialization failed", e) }
            catch (e: LinkageError) { fail("Cast+ native dependency failed", e) }
        }
        handler.postDelayed({
            if (generation == epoch && state.value.status == Status.STARTING) fail("Cast+ bind timed out")
        }, 20_000)
    }

    private fun bind(generation: Int) {
        listener = object : IEventListener.Stub() {
            override fun onEvent(event: Event?): Boolean {
                val id = event?.eventId ?: return false
                handler.post { if (enabled && generation == epoch) this@CastPlusReceiver.event(id, null) }
                return true
            }
            override fun onDisplayEvent(id: Int, info: DisplayInfo?): Boolean {
                handler.post { if (enabled && generation == epoch) event(id, info) }
                return true
            }
        }
        client = PlayerClient.getInstance()
        if (call { client!!.registerCallback(listener) } != true || call { client!!.init(context) } != true)
            fail("Cast+ service bind rejected")
    }

    private fun event(id: Int, info: DisplayInfo?) {
        Diagnostics.log("SDK event $id")
        Timber.d("Cast+ event: %d", id)
        when (id) {
            Constant.EVENT_ID_SERVICE_BIND_SUCCESS -> {
                if (!updateVideoCapability() ||
                    call { client!!.setDiscoverable(true, discoveryInfo(DeviceInfoProvider(context).getDeviceName())) } != true ||
                    call { client!!.setAuthMode(AuthInfo(AuthInfo.AUTH_MODE_GENERIC)) } != true) {
                    fail("Cast+ capability or discovery rejected")
                } else mutableState.value = State(Status.READY)
            }
            Constant.EVENT_ID_SERVICE_BIND_FAILED, Constant.EVENT_ID_BINDER_DIED -> fail("Cast+ service disconnected")
            Constant.EVENT_ID_PIN_CODE_SHOW, Constant.EVENT_ID_CONFIRMATION_SHOW -> request(info)
            Constant.EVENT_ID_PIN_CODE_SHOW_FINISH -> {
                mutableState.value = state.value.copy(request = null)
            }
            Constant.EVENT_ID_CONNECT_REQ -> connected(info)
            Constant.EVENT_ID_PAUSED -> {
                if (gate.token != null && !closing) {
                    gate.paused()
                    mutableState.value = state.value.copy(status = Status.PAUSED)
                    playIfReady()
                }
            }
            Constant.EVENT_ID_CASTING -> if (gate.token != null && !closing)
                mutableState.value = state.value.copy(status = Status.PLAYING)
            Constant.EVENT_ID_DEVICE_DISCONNECTED -> {
                val departed = info?.projectionDevice?.deviceId
                if (departed != null && device != null && departed != device?.deviceId) return
                // Do not accept a new session until teardown completes (or the SDK is rebound).
                clearSession()
                updateVideoCapability()
                mutableState.value = State(Status.READY)
            }
            Constant.EVENT_ID_RESOLUTION_UPDATE -> if (gate.token != null && info != null) {
                updateVideoSize(info)
            }
            Constant.EVENT_ID_NETWORK_QUALITY -> if (gate.token != null && info != null) {
                playbackSummary?.networkQuality(info.networkQuality)
            }
        }
    }

    private fun request(info: DisplayInfo?) {
        val remote = info?.projectionDevice ?: return
        if (closing || device != null || (pendingDevice != null && pendingDevice?.deviceId != remote.deviceId)) {
            call { client?.setConnectRequestChooseResult(ConnectRequestChoice(Constant.CONNECT_REQ_CHOICE_REJECT, remote)) }
            return
        }
        pendingDevice = remote
        val old = state.value.request
        val request = Request(old?.token ?: UUID.randomUUID().toString(), remote.deviceName.orEmpty(),
            info.pinCode.orEmpty(), old?.accepted ?: false)
        mutableState.value = State(Status.PAIRING, request = request)
        if (old == null) {
            try {
                context.startActivity(Intent(context, ConnectActivity::class.java).apply {
                    putExtra(TOKEN, request.token)
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK
                })
            } catch (e: Exception) { fail("Cannot show Cast+ confirmation", e); return }
            handler.postDelayed({ if (state.value.request?.token == request.token) end() }, 60_000)
        }
    }

    fun answer(token: String, allow: Boolean, remember: Boolean = false) {
        val request = state.value.request?.takeIf { it.token == token && !it.accepted } ?: return
        val remote = pendingDevice ?: return
        val choice = if (!allow) Constant.CONNECT_REQ_CHOICE_REJECT else if (remember)
            Constant.CONNECT_REQ_CHOICE_ALWAYS else Constant.CONNECT_REQ_CHOICE_ONCE
        if (call { client?.setConnectRequestChooseResult(ConnectRequestChoice(choice, remote)) } != true) {
            fail("Cast+ confirmation rejected"); return
        }
        if (allow) mutableState.value = state.value.copy(request = request.copy(accepted = true))
        else end()
    }

    private fun updateVideoSize(info: DisplayInfo) {
        val width = info.videoWidth
        val height = info.videoHeight
        if (width <= 0 || height <= 0) return
        if (width == state.value.width && height == state.value.height) return
        Diagnostics.log("Cast+ stream • $width × $height")
        playbackSummary?.streamSize(width, height)
        mutableState.value = state.value.copy(width = width, height = height)
    }

    private fun connected(info: DisplayInfo?) {
        val remote = info?.projectionDevice ?: return
        if (device?.deviceId == remote.deviceId && gate.token != null) return
        if (device != null && device?.deviceId != remote.deviceId) {
            end()
            clearSession()
        } else if (closing) { call { client?.disconnectDevice(remote) }; return }
        device = remote; pendingDevice = null
        val token = UUID.randomUUID().toString()
        gate.begin(token)
        // Rotation can update the next request while this session is playing.
        val requested = displayProfile?.description.orEmpty()
        playbackSummary = PlaybackSummary(requested, groupMHz(), fallbackFromFps)
        mutableState.value = State(Status.CONNECTING, token, remote.deviceName.orEmpty(), requestedVideo = requested)
        updateVideoSize(info)
        try {
            val owner = PlaybackSessions.begin(context, Source.CAST_PLUS) { end(token) } ?: return
            playbackSessionId = owner.id
            context.startActivity(Intent(context, CastPlusPlayerActivity::class.java).apply {
                putExtra(TOKEN, token)
                putExtra(PlaybackSessions.EXTRA_SESSION, owner.id)
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
            })
        } catch (e: Exception) { fail("Cannot open Cast+ player", e) }
        handler.postDelayed({
            if (state.value.session == token && surface == null) fail("Cast+ player did not become ready")
        }, 20_000)
    }

    fun setSurface(token: String, value: Surface?) {
        if (gate.token != token) return
        surface = value?.takeIf { it.isValid }
        gate.surface(token, surface != null)
        if (surface == null) call { device?.let { client?.pause(it) } }
        else playIfReady()
    }
    fun setVisible(token: String, visible: Boolean) {
        if (gate.token != token) return
        gate.visible(token, visible)
        if (!visible) call { device?.let { client?.pause(it) } }
        else playIfReady()
    }
    private fun playIfReady() {
        val target = surface?.takeIf { it.isValid } ?: return
        val remote = device ?: return
        if (!gate.canPlay() || closing) return
        if (call { client?.setHiSightSurface(target) } == true &&
            call { client?.play(TrackControl(remote.deviceId, TrackControl.TRACK_ALL)) } == true) {
            gate.started()
            mutableState.value = state.value.copy(status = Status.PLAYING)
        } else fail("Cast+ player rejected Surface or play")
    }
    fun end(token: String? = gate.token) {
        if (token != null && token != gate.token) return
        val remote = device ?: pendingDevice ?: return
        val owner = playbackSessionId
        playbackSessionId = null
        if (owner != null) PlaybackSessions.end(owner, disconnect = false)
        closing = true
        gate.token?.let(gate::end)
        surface = null
        mutableState.value = State(Status.DISCONNECTING)
        call { client?.pause(remote) }
        call { client?.disconnectDevice(remote) }
        val generation = epoch
        handler.postDelayed({
            if (closing && enabled && generation == epoch) { stop(); start() }
        }, 5_000)
    }
    private fun clearSession() {
        val owner = playbackSessionId
        playbackSessionId = null
        if (owner != null) PlaybackSessions.end(owner, disconnect = false)
        gate.token?.let(gate::end)
        surface = null; device = null; pendingDevice = null; closing = false
        playbackSummary = null
    }
    /** Keep the SDK discovery name aligned with the app's naming setting. */
    fun updateDisplayName(name: String) {
        if (!enabled || state.value.status !in setOf(Status.READY, Status.PAIRING,
                Status.CONNECTING, Status.PLAYING, Status.PAUSED)) return
        if (call { client?.setDiscoverable(true, discoveryInfo(name)) } != true) {
            Timber.w("Cast+ discovery name update failed")
        }
    }

    fun stop() {
        enabled = false; epoch++; initializing?.cancel(); initializing = null
        handler.removeCallbacksAndMessages(null)
        call { client?.setDiscoverable(false, DeviceInfo(DeviceInfoProvider(context).getDeviceName(), DeviceInfo.TYPE_TV)) }
        call { device?.let { client?.disconnectDevice(it) } }
        call { listener?.let { client?.unregisterCallback(it) } }
        call { client?.deinit() }
        client = null; listener = null
        displayProfile = null
        fallbackFromFps = null
        clearSession()
        mutableState.value = State()
        if (current === this) current = null
    }
    private fun fail(message: String, error: Throwable? = null) {
        Diagnostics.log(message + (error?.let { " • ${it.javaClass.simpleName}" } ?: ""))
        Timber.w(error, message)
        stop()
        current = this
        mutableState.value = State(Status.ERROR)
    }
    private inline fun <T> call(block: () -> T): T? = try { block() }
    catch (e: Exception) { Timber.w(e, "Cast+ SDK call failed"); null }
    catch (e: LinkageError) { Timber.w(e, "Cast+ SDK dependency failed"); null }
}
