package top.jast.miracastreceiver.castplus

/** Counts TextureView updates on the main thread. A stalled stream must eventually read zero. */
internal class RenderedFrameRate(private var startMs: Long) {
    private var frames = 0

    fun onFrame() {
        frames++
    }

    fun sample(nowMs: Long): Double? {
        val elapsed = nowMs - startMs
        if (elapsed < 1000) return null
        val rate = frames * 1000.0 / elapsed
        frames = 0
        startMs = nowMs
        return rate
    }
}
