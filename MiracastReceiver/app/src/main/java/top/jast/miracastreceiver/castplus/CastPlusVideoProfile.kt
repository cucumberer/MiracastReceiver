package top.jast.miracastreceiver.castplus

import android.content.Context
import android.media.MediaCodecList
import top.jast.miracastreceiver.util.AppSettings
import top.jast.miracastreceiver.util.nativeDisplayResolution

/** Zero selects the original automatic resolution or bitrate. Mbps uses decimal units. */
internal data class CastPlusVideoSettings(
    val resolution: Int = 0,
    val fps: Int = 30,
    val bitrateMbps: Int = 0,
    val showStats: Boolean = false
) {
    companion object {
        val resolutions = listOf(0, 720, 1080, 1440, 2160)
        val rates = listOf(30, 60)
        val bitrates = (0..20).toList()

        fun fromStored(resolution: Int, fps: Int, bitrateMbps: Int, showStats: Boolean) =
            CastPlusVideoSettings(
                resolution.takeIf { it in resolutions } ?: 0,
                fps.takeIf { it in rates } ?: 30,
                bitrateMbps.takeIf { it in bitrates } ?: 0,
                showStats
            )
    }

    init {
        require(resolution in resolutions && fps in rates && bitrateMbps in bitrates)
    }
}

internal data class CastPlusVideoProfile(val screenWidth: Int, val screenHeight: Int,
    val videoWidth: Int, val videoHeight: Int, val bitrate: Int, val fps: Int) {
    val description: String get() {
        val mbps = java.math.BigDecimal.valueOf(bitrate.toLong(), 6).setScale(2, java.math.RoundingMode.HALF_UP)
            .stripTrailingZeros().toPlainString()
        return "${videoWidth} × $videoHeight • $fps FPS • $mbps Mbps"
    }
}

internal fun chooseCastPlusVideoProfile(screenWidth: Int, screenHeight: Int, rotation: Int = 0,
    settings: CastPlusVideoSettings = CastPlusVideoSettings(),
    supports: (Int, Int, Int) -> Boolean): CastPlusVideoProfile {
    require(screenWidth >= 2 && screenHeight >= 2)
    val longEdge = maxOf(screenWidth, screenHeight)
    val shortEdge = minOf(screenWidth, screenHeight)
    val portrait = rotation % 180 != 0
    val displayW = if (portrait) shortEdge else longEdge
    val displayH = if (portrait) longEdge else shortEdge
    fun scaled(edge: Int): Pair<Int, Int> = if (portrait) {
        maxOf(2, (shortEdge.toLong() * edge / longEdge).toInt() and -2) to maxOf(2, edge and -2)
    } else {
        maxOf(2, edge and -2) to maxOf(2, (shortEdge.toLong() * edge / longEdge).toInt() and -2)
    }
    // Fit within the chosen 16:9 box without stretching, upscaling or changing the display size.
    val lines = settings.resolution
    val limit = if (lines == 0) longEdge else minOf(longEdge.toLong(), lines * 16L / 9,
        longEdge.toLong() * lines / shortEdge).toInt()
    val candidates = (listOf(limit) + listOf(3840, 2560, 2160, 1920, 1600, 1280, 1080, 960, 720, 640)
        .filter { it < limit }).map(::scaled).distinct()
    // Prefer resolution. Request 60 only if the decoder supports it at that size.
    val (size, fps) = candidates.firstNotNullOfOrNull { size ->
        val (w, h) = size
        when {
            settings.fps == 60 && supports(w, h, 60) -> size to 60
            supports(w, h, 30) -> size to 30
            else -> null
        }
    } ?: (scaled(minOf(limit, 720)) to 30)
    val (videoW, videoH) = size
    val pixels = videoW.toLong() * videoH
    val bitrate = when {
        settings.bitrateMbps != 0 -> settings.bitrateMbps * 1_000_000
        // Huawei SDK rejects capability bitrates above 20 Mbps, including on 4K panels.
        pixels > 2560L * 1440 -> 20_000_000
        pixels > 1920L * 1080 -> 16_000_000
        pixels > 1280L * 720 -> 10_000_000
        else -> 5_242_880
    }
    return CastPlusVideoProfile(displayW, displayH, videoW, videoH, bitrate, fps)
}

/** Try the existing 30 FPS defaults if the SDK rejects an experimental request. */
internal fun declareVideoProfile(settings: CastPlusVideoSettings,
    resolve: (CastPlusVideoSettings) -> CastPlusVideoProfile,
    accept: (CastPlusVideoProfile) -> Boolean): CastPlusVideoProfile? {
    return sequenceOf(settings, settings.copy(fps = 30), CastPlusVideoSettings(settings.resolution),
        CastPlusVideoSettings())
        .distinct().map(resolve).distinct().firstOrNull(accept)
}

internal class CastPlusVideoCapabilities(context: Context) {
    private val display = nativeDisplayResolution(context)
    private val rotation = AppSettings.getCastPlusRotation(context)
    private val decoders = runCatching {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.filter { !it.isEncoder }.mapNotNull { codec ->
            runCatching {
                if (codec.supportedTypes.none { it.equals("video/avc", true) }) return@runCatching null
                if (codec.name.startsWith("OMX.google.") || codec.name.startsWith("c2.android.")) return@runCatching null
                codec.getCapabilitiesForType("video/avc").videoCapabilities
            }.getOrNull()
        }
    }.getOrDefault(emptyList())

    fun profile(settings: CastPlusVideoSettings) =
        chooseCastPlusVideoProfile(display.first, display.second, rotation, settings) { width, height, fps ->
            decoders.any {
                runCatching { it.areSizeAndRateSupported(width, height, fps.toDouble()) }.getOrDefault(false)
            }
        }
}
