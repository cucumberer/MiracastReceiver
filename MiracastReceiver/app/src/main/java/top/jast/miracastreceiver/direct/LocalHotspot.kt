package top.jast.miracastreceiver.direct

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.net.wifi.WifiManager.LocalOnlyHotspotReservation
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi

/** Keep the reservation through pairing and playback, even when the controls aren't visible. */
@RequiresApi(26)
internal class LocalHotspot(
    private val started: (String?, String?) -> Unit,
    private val ended: (String) -> Unit
) : WifiManager.LocalOnlyHotspotCallback() {
    private var reservation: LocalOnlyHotspotReservation? = null
    private var closed = false

    @SuppressLint("MissingPermission")
    fun start(context: Context) {
        val manager = context.getSystemService(WifiManager::class.java)
            ?: throw DirectError("Wi-Fi unavailable")
        manager.startLocalOnlyHotspot(this, Handler(Looper.getMainLooper()))
    }

    @Suppress("DEPRECATION")
    override fun onStarted(value: LocalOnlyHotspotReservation) {
        if (closed) {
            runCatching { value.close() }
            return
        }
        reservation = value
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                val config = value.softApConfiguration
                started(config.ssid, config.passphrase)
            } else {
                val config = value.wifiConfiguration
                started(config?.SSID?.removeSurrounding("\""), config?.preSharedKey?.removeSurrounding("\""))
            }
        } catch (e: Exception) {
            close()
            ended("Cannot read hotspot credentials • ${e.javaClass.simpleName}")
        }
    }

    override fun onFailed(reason: Int) {
        if (closed) return
        val detail = when (reason) {
            ERROR_NO_CHANNEL -> "no channel available"
            ERROR_INCOMPATIBLE_MODE -> "incompatible Wi-Fi mode"
            ERROR_TETHERING_DISALLOWED -> "firmware or user policy"
            else -> "unavailable"
        }
        ended("Hotspot failed ($reason) • $detail")
    }

    override fun onStopped() {
        reservation = null
        if (!closed) ended("Android stopped the hotspot")
    }

    fun close() {
        closed = true
        runCatching { reservation?.close() }
        reservation = null
    }
}
