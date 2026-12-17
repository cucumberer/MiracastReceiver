package top.jast.miracastreceiver.castplus

import com.huawei.castpluskit.Constant
import org.junit.Assert.*
import org.junit.Test

class PlaybackSummaryTest {
    private val summary = PlaybackSummary("1280 × 720 • 30 FPS • 5 Mbps", 2412)

    @Test fun marksRateFallbackWithoutReplacingTheActualRequest() {
        val request = "1280 × 720 • 30 FPS • 5 Mbps"
        val report = PlaybackSummary(request, fallbackFromFps = 60).report(0, 0f)
        assertTrue(report.contains("Requested  $request"))
        assertTrue(report.contains("60 FPS selected  •  Fallback used"))
        assertFalse(summary.report(0, 0f).contains("Fallback"))
    }

    @Test fun distinguishesTheRequestAndStreamAndRecordsIrregularUpdates() {
        summary.resume(0)
        summary.streamSize(960, 540)
        repeat(20) { summary.frame(it * 50L) }
        assertEquals(20.0, summary.sample(1000)!!, 0.001)
        repeat(40) { summary.frame(1000 + it * 50L) }
        assertEquals(20.0, summary.sample(3000)!!, 0.001)
        summary.streamSize(0, 0)
        summary.pause(3000)
        val report = summary.report(5000, 60f)
        assertTrue(report.contains("1280 × 720 • 30 FPS • 5 Mbps"))
        assertTrue(report.contains("960 × 540  •  TV 60.0 Hz"))
        assertTrue(report.contains("3.0 s  •  20.0 FPS average"))
        assertTrue(report.contains("Longest 50 ms"))
        assertTrue(report.contains("2412 MHz"))
    }

    @Test fun freezeAcrossSeveralSnapshotsCountsOnceAndIncludesZeroRate() {
        summary.resume(0)
        repeat(30) { summary.frame(it * 33L) }
        summary.sample(1000)
        summary.sample(2000)
        for (now in listOf(2000L, 3000L)) {
            assertTrue(summary.report(now, 60f).contains("Gaps ≥ 250 ms  1"))
        }
        summary.frame(4000)
        summary.pause(4250)
        val report = summary.report(6000, 60f)
        assertTrue(report.contains("0.0 – 30.0"))
        assertTrue(report.contains("Gaps ≥ 250 ms  2"))
        assertTrue(report.contains("Longest 3043 ms"))
    }

    @Test fun pauseAndBackgroundTimeAreExcluded() {
        summary.frame(0)
        summary.resume(1000)
        summary.frame(1100)
        summary.pause(1200)
        summary.pause(2000)
        summary.frame(7000)
        summary.resume(9000)
        summary.frame(9010)
        summary.resume(9500)
        summary.pause(9800)
        val report = summary.report(12000, 0f)
        assertTrue(report.contains("1.0 s  •  2.0 FPS average"))
        assertTrue(report.contains("Gaps ≥ 250 ms  1"))
        assertTrue(report.contains("Longest 790 ms"))
        assertFalse(report.contains("TV "))
        assertTrue(report.contains("2412 MHz"))
    }

    @Test fun sdkExceptionsAreSeparateFromQualityAndUnknownDataStaysUnknown() {
        val fresh = PlaybackSummary("test")
        fresh.resume(0)
        val empty = fresh.report(200, 0f)
        assertTrue(empty.contains("unreported"))
        assertTrue(empty.contains("No video updates"))
        assertFalse(empty.contains("FPS average"))
        assertFalse(empty.contains("MHz"))
        fresh.networkQuality(Constant.NETWORK_QUALITY_GENERAL)
        fresh.networkQuality(Constant.NETWORK_QUALITY_BAD)
        fresh.networkQuality(Constant.NETWORK_QUALITY_EXCEPTION)
        fresh.networkQuality(Constant.NETWORK_QUALITY_GOOD)
        fresh.networkQuality(0)
        assertTrue(fresh.report(500, 60f).contains("(worst)  bad  •  Alerts  1"))
    }
}
