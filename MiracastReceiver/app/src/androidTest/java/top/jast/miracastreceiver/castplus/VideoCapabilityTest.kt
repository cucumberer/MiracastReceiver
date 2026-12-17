package top.jast.miracastreceiver.castplus

import org.junit.Assert.*
import org.junit.Test

/** Exercise Huawei's Parcelable implementation after D8 compilation. */
class VideoCapabilityTest {
    @Test fun sdkReceivesVideoRequestSeparatelyFromDisplaySize() {
        val request = CastPlusVideoProfile(3840, 2160, 1920, 1080, 14_000_000, 60).toCapability()
        assertEquals(3840, request.screenWidth)
        assertEquals(2160, request.screenHeight)
        assertEquals(1920, request.videoWidth)
        assertEquals(1080, request.videoHeight)
        assertEquals(14_000_000, request.videoBitrate)
        assertEquals(60, request.videoFps)
        assertFalse(request.getIsSupportRemoteCtrl())
    }
}
