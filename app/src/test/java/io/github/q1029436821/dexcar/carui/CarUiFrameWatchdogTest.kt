package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarUiFrameWatchdogTest {
    @Test fun failedRestartRetriesTwiceAfterCooldownEvenWhenSourceIsGone() {
        val watch = CarUiFrameWatchdog()
        watch.restartFinished(10_000, rebuilt = false)
        assertFalse(watch.shouldRetry(39_999))
        assertTrue(watch.shouldRetry(40_000))
        watch.restartFinished(41_000, rebuilt = false)
        assertFalse(watch.shouldRetry(70_999))
        assertTrue(watch.shouldRetry(71_000))
        watch.restartFinished(72_000, rebuilt = false)
        assertFalse(watch.shouldRetry(200_000))
        watch.restartFinished(201_000, rebuilt = true)
        assertFalse(watch.shouldRetry(300_000))
    }

    @Test fun detectsZeroFirstFrameWithoutWaitingForAnyEncoderOutput() {
        val watch = CarUiFrameWatchdog()
        assertFalse(watch.observe(0, true, 0, 0))
        assertFalse(watch.observe(7_999, true, 0, 0))
        assertTrue(watch.observe(8_000, true, 0, 0))
    }

    @Test fun detectsFramesProducedButNeverWrittenEvenAfterFirstFrameTimeout() {
        val watch = CarUiFrameWatchdog()
        assertFalse(watch.observe(0, true, 0, 0))
        assertFalse(watch.observe(1_000, true, 10, 0))
        assertFalse(watch.observe(7_999, true, 80, 0))
        assertTrue(watch.observe(8_000, true, 90, 0))
    }

    @Test fun writtenProgressResetsTheStallTimerEvenWhenSourceCountDoesNotMove() {
        val watch = CarUiFrameWatchdog()
        assertFalse(watch.observe(0, true, 10, 10))
        assertFalse(watch.observe(5_000, true, 10, 11))
        assertFalse(watch.observe(12_999, true, 10, 11))
        assertTrue(watch.observe(13_000, true, 10, 11))
    }

    @Test fun sourceProgressAloneDoesNotHideAStalledVideoPipeline() {
        val watch = CarUiFrameWatchdog()
        assertFalse(watch.observe(0, true, 0, 0))
        assertFalse(watch.observe(1_000, true, 10, 10))
        assertFalse(watch.observe(2_000, true, 20, 10))
        assertFalse(watch.observe(8_999, true, 80, 10))
        assertTrue(watch.observe(9_000, true, 90, 10))
    }

    @Test fun resetsDuringOwnershipOrTcpLossAndStartsFreshDeadline() {
        val watch = CarUiFrameWatchdog()
        assertFalse(watch.observe(0, true, 10, 10))
        assertFalse(watch.observe(7_000, true, 10, 10))
        assertFalse(watch.observe(7_500, false, 10, 10))
        assertFalse(watch.observe(8_000, true, 10, 10))
        assertFalse(watch.observe(15_999, true, 10, 10))
        assertTrue(watch.observe(16_000, true, 10, 10))
    }

    @Test fun restartRequiresNewFramesAndHonorsCooldown() {
        val watch = CarUiFrameWatchdog()
        watch.observe(0, true, 0, 0)
        assertTrue(watch.observe(8_000, true, 0, 0))
        watch.restarted(10_000)
        assertFalse(watch.observe(30_000, true, 10, 10))
        assertFalse(watch.observe(31_000, true, 11, 11))
        assertFalse(watch.observe(39_999, true, 11, 11))
        assertTrue(watch.observe(40_000, true, 11, 11))
        watch.restarted(41_000)
        assertFalse(watch.observe(99_000, true, 11, 11))
    }
}