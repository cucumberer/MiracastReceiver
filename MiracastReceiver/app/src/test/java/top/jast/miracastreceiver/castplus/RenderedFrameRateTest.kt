package top.jast.miracastreceiver.castplus

import org.junit.Assert.*
import org.junit.Test

class RenderedFrameRateTest {
    @Test fun usesElapsedTimeAndPreservesFramesUntilSampleReady() {
        val meter = RenderedFrameRate(500)
        repeat(30) { meter.onFrame() }
        assertNull(meter.sample(1499))
        repeat(45) { meter.onFrame() }
        assertEquals(60.0, meter.sample(1750)!!, 0.001)
        repeat(30) { meter.onFrame() }
        assertEquals(29.97, meter.sample(2751)!!, 0.01)
    }

    @Test fun frozenStreamDropsToZeroAndResumesWithoutCarryingOverOldFrames() {
        val meter = RenderedFrameRate(0)
        repeat(25) { meter.onFrame() }
        assertEquals(25.0, meter.sample(1000)!!, 0.001)
        assertEquals(0.0, meter.sample(2000)!!, 0.001)
        repeat(48) { meter.onFrame() }
        assertEquals(48.0, meter.sample(3000)!!, 0.001)
    }
}
