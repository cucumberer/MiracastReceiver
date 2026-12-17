package top.jast.miracastreceiver.castplus

import com.huawei.castpluskit.Constant
import java.util.Locale

/** One Cast+ connection. All calls run on the main thread. No per-frame objects or logs. */
internal class PlaybackSummary(
    private val request: String,
    private val groupMHz: Int? = null,
    private val fallbackFromFps: Int? = null
) {
    private var start: Long? = null
    private var elapsed = 0L
    private var frames = 0L
    private var lastFrame = -1L
    private var gaps = 0
    private var longest = 0L
    private var meter: RenderedFrameRate? = null
    private var low = Double.POSITIVE_INFINITY
    private var high = 0.0
    private var size = "unknown"
    private var worstQuality: Int? = null
    private var exceptions = 0

    fun streamSize(width: Int, height: Int) {
        if (width > 0 && height > 0) size = "$width × $height"
    }

    fun networkQuality(quality: Int) {
        when (quality) {
            Constant.NETWORK_QUALITY_EXCEPTION -> exceptions++
            in Constant.NETWORK_QUALITY_WORSE..Constant.NETWORK_QUALITY_GOOD ->
                worstQuality = minOf(worstQuality ?: quality, quality)
        }
    }

    fun resume(now: Long) {
        if (start != null) return
        start = now
        meter = RenderedFrameRate(now)
    }

    fun frame(now: Long) {
        if (start == null) return
        meter?.onFrame()
        frames++
        recordGap(now)
        lastFrame = now
    }

    private fun recordGap(now: Long) {
        if (lastFrame < 0) return
        val gap = now - lastFrame
        if (gap >= GAP_MS) gaps++
        longest = maxOf(longest, gap)
    }

    fun sample(now: Long): Double? = meter?.sample(now)?.also {
        low = minOf(low, it)
        high = maxOf(high, it)
    }

    fun pause(now: Long) {
        val began = start ?: return
        sample(now)
        recordGap(now)
        elapsed += now - began
        start = null
        lastFrame = -1L
        meter = null
    }

    /** Include a freeze still in progress without counting it again at every checkpoint. */
    fun report(now: Long, refreshHz: Float): String {
        val duration = elapsed + (start?.let { now - it } ?: 0L)
        val tail = if (lastFrame >= 0) now - lastFrame else 0L
        val gapCount = gaps + if (tail >= GAP_MS) 1 else 0
        val quality = when (worstQuality) {
            Constant.NETWORK_QUALITY_GOOD -> "good"
            Constant.NETWORK_QUALITY_GENERAL -> "fair"
            Constant.NETWORK_QUALITY_BAD -> "bad"
            Constant.NETWORK_QUALITY_WORSE -> "very bad"
            else -> "unreported"
        }
        fun decimal(value: Double) = String.format(Locale.US, "%.1f", value)
        return buildString {
            appendLine("Requested  ${request.ifBlank { "unknown" }}")
            if (fallbackFromFps != null) appendLine("$fallbackFromFps FPS selected  •  Fallback used")
            append("Stream  $size")
            if (refreshHz > 0) append("  •  TV ${decimal(refreshHz.toDouble())} Hz")
            appendLine()
            append("Playing  ${decimal(duration / 1000.0)} s")
            if (duration >= 1000) append("  •  ${decimal(frames * 1000.0 / duration)} FPS average")
            appendLine()
            if (low.isFinite()) appendLine("Sampled FPS  ${decimal(low)} – ${decimal(high)}")
            if (frames == 0L) appendLine("No video updates observed")
            else appendLine("Gaps ≥ $GAP_MS ms  $gapCount  •  Longest ${maxOf(longest, tail)} ms")
            if (groupMHz != null && groupMHz > 0) appendLine("Wi-Fi Direct group  $groupMHz MHz")
            append("SDK network (worst)  $quality")
            if (exceptions > 0) append("  •  Alerts  $exceptions")
        }
    }

    private companion object {
        const val GAP_MS = 250L
    }
}
