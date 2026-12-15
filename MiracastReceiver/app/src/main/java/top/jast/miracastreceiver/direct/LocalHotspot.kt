package top.jast.miracastreceiver.direct

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.SoftApConfiguration
import android.net.wifi.WifiManager
import android.net.wifi.WifiManager.LocalOnlyHotspotReservation
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import top.jast.miracastreceiver.util.Diagnostics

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
                val security = when (config.securityType) {
                    SoftApConfiguration.SECURITY_TYPE_OPEN -> "open"
                    SoftApConfiguration.SECURITY_TYPE_WPA2_PSK -> "WPA2"
                    SoftApConfiguration.SECURITY_TYPE_WPA3_SAE_TRANSITION -> "WPA2/WPA3"
                    SoftApConfiguration.SECURITY_TYPE_WPA3_SAE -> "WPA3"
                    else -> "type ${config.securityType}"
                }
                Diagnostics.log("Hotspot • Security $security • Hidden ${config.isHiddenSsid}")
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
