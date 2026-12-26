package io.github.q1029436821.dexcar.spike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EncoderSelfCheckTest {
    private val surfaceColor = 2130708361 // MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
    private val good = EncoderSelfCheckInfo(
        codecName = "c2.qti.avc.encoder",
        mime = "video/avc",
        requestedWidth = 1280,
        requestedHeight = 720,
        requestedFps = 30,
        actualWidth = 1280,
        actualHeight = 720,
        actualFps = 30,
        bitrateKbps = 4000,
        colorFormat = surfaceColor,
        colorReported = true,
        expectedColorFormat = surfaceColor,
        surfaceValid = true,
        hardware = true,
        encoderMode = "HARDWARE_ONLY",
    )

    @Test fun hardwareSurfaceEncoderAtTargetResolutionPasses() {
        assertTrue(good.surfaceInput)
        assertTrue(good.ok)
        val line = good.line()
        assertTrue(line.startsWith("ENCODER-SELFCHECK ok=true "))
        assertTrue(line.contains("codec=c2.qti.avc.encoder"))
        assertTrue(line.contains("requested=1280x720@30 actual=1280x720@30"))
        assertTrue(line.contains("surfaceInput=true hardware=true"))
    }

    @Test fun softwareFallbackAndNonSurfaceInputAreFlagged() {
        val software = good.copy(hardware = false)
        assertFalse(software.ok)
        assertTrue(software.line().contains("ok=false"))
        assertTrue(software.line().contains("hardware=false"))

        val cpuBuffer = good.copy(colorFormat = 21, colorReported = true)
        assertFalse(cpuBuffer.surfaceInput)
        assertFalse(cpuBuffer.ok)

        val invalidSurface = good.copy(surfaceValid = false)
        assertFalse(invalidSurface.surfaceInput)
        assertFalse(invalidSurface.ok)
    }

    @Test fun wrongResolutionOrFrameRateIsFlagged() {
        assertFalse(good.copy(actualWidth = 1920, actualHeight = 1080).ok)
        assertFalse(good.copy(actualFps = 60).ok)
        assertFalse(good.copy(codecName = null).ok)
        assertEquals("ENCODER-SELFCHECK", good.line().substringBefore(' '))
    }
}
