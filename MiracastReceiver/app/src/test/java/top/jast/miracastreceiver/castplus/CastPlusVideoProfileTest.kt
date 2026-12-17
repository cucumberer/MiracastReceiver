package top.jast.miracastreceiver.castplus

import org.junit.Assert.*
import org.junit.Test

class CastPlusVideoProfileTest {
    @Test fun defaultsKeepOriginalVideoLadderAndStatsHidden() {
        assertEquals(CastPlusVideoSettings(0, 30, 0, false), CastPlusVideoSettings())
        val ladder = mapOf(720 to 5_242_880, 1080 to 10_000_000, 1440 to 16_000_000, 2160 to 20_000_000)
        for ((height, bitrate) in ladder) {
            val width = height * 16 / 9
            val profile = chooseCastPlusVideoProfile(width, height) { _, _, fps ->
                assertEquals(30, fps)
                true
            }
            assertEquals(CastPlusVideoProfile(width, height, width, height, bitrate, 30), profile)
        }
    }

    @Test fun allManualResolutionsAndRatesReachSupportedDecoders() {
        for (height in listOf(720, 1080, 1440, 2160)) {
            for (fps in listOf(30, 60)) {
                for (mbps in 1..20) {
                    val settings = CastPlusVideoSettings(height, fps, mbps)
                    val p = chooseCastPlusVideoProfile(3840, 2160, 90, settings) { _, _, _ -> true }
                    assertEquals(CastPlusVideoProfile(2160, 3840, height, height * 16 / 9,
                        mbps * 1_000_000, fps), p)
                }
            }
        }
    }

    @Test fun manualResolutionPreservesAspectAndNeverUpscales() {
        val hd = CastPlusVideoSettings(resolution = 720)
        val tablet = chooseCastPlusVideoProfile(2400, 1600, settings = hd) { _, _, _ -> true }
        assertEquals(1080 to 720, tablet.videoWidth to tablet.videoHeight)
        val tv = chooseCastPlusVideoProfile(1920, 1080, settings = hd.copy(resolution = 2160)) { _, _, _ -> true }
        assertEquals(1920 to 1080, tv.videoWidth to tv.videoHeight)
    }

    @Test fun preserveSizeWhenOnlyLowerResolutionsCanRunAt60() {
        val settings = CastPlusVideoSettings(1080, 60)
        val profile = chooseCastPlusVideoProfile(3840, 2160, settings = settings) { _, height, fps ->
            fps == 30 || height <= 720
        }
        assertEquals("1920 × 1080 • 30 FPS • 10 Mbps", profile.description)
    }

    @Test fun unsupportedSizeCanFallBackToSmaller60OrConservative30() {
        val settings = CastPlusVideoSettings(2160, 60)
        val supported = chooseCastPlusVideoProfile(3840, 2160, settings = settings) { w, _, _ -> w <= 1280 }
        assertEquals("1280 × 720 • 60 FPS • 5.24 Mbps", supported.description)
        val unknown = chooseCastPlusVideoProfile(3840, 2160, settings = settings) { _, _, _ -> false }
        assertEquals(30, unknown.fps)
        assertTrue(unknown.videoWidth <= 720)
    }

    @Test fun invalidPersistedValuesCannotBreakStartupOrExceedSdkLimits() {
        assertEquals(CastPlusVideoSettings(), CastPlusVideoSettings.fromStored(-1, 120, 21, false))
        assertEquals(CastPlusVideoSettings(720, 60, 0, true),
            CastPlusVideoSettings.fromStored(720, 60, Int.MIN_VALUE, true))
    }

    @Test fun sdkRejectionRelaxesRateThenBitrateBeforeRetryingDefaults() {
        val attempts = mutableListOf<CastPlusVideoProfile>()
        val result = declareVideoProfile(CastPlusVideoSettings(720, 60, 7),
            { chooseCastPlusVideoProfile(1920, 1080, settings = it) { _, _, _ -> true } }
        ) {
            attempts.add(it)
            it.videoHeight == 1080
        }
        assertEquals(listOf("1280 × 720 • 60 FPS • 7 Mbps", "1280 × 720 • 30 FPS • 7 Mbps",
            "1280 × 720 • 30 FPS • 5.24 Mbps", "1920 × 1080 • 30 FPS • 10 Mbps"),
            attempts.map { it.description })
        assertEquals(attempts.last(), result)
    }

    @Test fun failedSdkRequestIsNeverRetriedWithIdenticalParameters() {
        var count = 0
        val result = declareVideoProfile(CastPlusVideoSettings(2160, 60),
            { chooseCastPlusVideoProfile(1920, 1080, settings = it) { _, _, fps -> fps == 30 } }
        ) {
            count++
            false
        }
        assertNull(result)
        assertEquals(1, count)
    }

    @Test fun nativeUsbPhoneResolutionIsNotClampedToASquare() {
        val p = chooseCastPlusVideoProfile(1080, 2160) { _, _, _ -> true }
        assertEquals(2160, p.screenWidth)
        assertEquals(1080, p.screenHeight)
        assertEquals(2160, p.videoWidth)
        assertEquals(1080, p.videoHeight)
        assertEquals(16_000_000, p.bitrate)
    }

    @Test fun quarterTurnsSwapActualDimensions() {
        for (angle in listOf(90, 270)) {
            val p = chooseCastPlusVideoProfile(1080, 2160, angle) { _, _, _ -> true }
            assertEquals(1080, p.screenWidth)
            assertEquals(2160, p.screenHeight)
            assertEquals(1080, p.videoWidth)
            assertEquals(2160, p.videoHeight)
        }
    }

    @Test fun noDeviceSpecificResolutionIsHardcoded() {
        val p = chooseCastPlusVideoProfile(3840, 2160, 90) { _, _, _ -> true }
        assertEquals(2160, p.videoWidth)
        assertEquals(3840, p.videoHeight)
        val phone = chooseCastPlusVideoProfile(1440, 3120, 270) { _, _, _ -> true }
        assertEquals(1440, phone.videoWidth)
        assertEquals(3120, phone.videoHeight)
    }

    @Test fun highResolutionProfilesStayWithinHuaweiSdkBitrateLimit() {
        for ((w, h) in listOf(3840 to 2160, 1440 to 3120, 7680 to 4320)) {
            for (rotation in listOf(0, 90, 180, 270)) {
                val profile = chooseCastPlusVideoProfile(w, h, rotation) { _, _, _ -> true }
                assertEquals(20_000_000, profile.bitrate)
            }
        }
    }

    @Test fun nativePanelOrderingDoesNotAffectTheDeclaration() {
        assertEquals(chooseCastPlusVideoProfile(1080, 2160, 90) { _, _, _ -> true },
            chooseCastPlusVideoProfile(2160, 1080, 90) { _, _, _ -> true })
    }

    @Test fun unsupportedVideoSizesFallBackWithoutChangingDeclaredPanelOrAspectRatio() {
        val p = chooseCastPlusVideoProfile(1080, 2160) { w, h, _ -> w <= 1920 && h <= 1080 }
        assertEquals(2160, p.screenWidth)
        assertEquals(1080, p.screenHeight)
        assertEquals(1920, p.videoWidth)
        assertEquals(960, p.videoHeight)
        val portrait = chooseCastPlusVideoProfile(1080, 2160, 90) { w, h, _ -> w <= 1080 && h <= 1920 }
        assertEquals(960, portrait.videoWidth)
        assertEquals(1920, portrait.videoHeight)
    }

    @Test fun fallbackAndOddPanelsKeepEvenVideoDimensions() {
        val p = chooseCastPlusVideoProfile(1081, 2161) { _, _, _ -> false }
        assertEquals(2161, p.screenWidth)
        assertEquals(1081, p.screenHeight)
        assertTrue(p.videoWidth <= 720 && p.videoHeight <= 720)
        assertEquals(0, p.videoWidth % 2)
        assertEquals(0, p.videoHeight % 2)
    }
}
