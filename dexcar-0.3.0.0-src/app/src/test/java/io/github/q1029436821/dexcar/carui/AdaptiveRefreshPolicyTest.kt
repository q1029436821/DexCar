package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveRefreshPolicyTest {
    @Test
    fun `static desktop drops to idle fps only after hold and idle confirmation`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 30)
        policy.noteInput(1_000L)
        policy.noteContentChanged(1_000L)
        assertEquals(30, policy.targetFps(1_500L))
        assertTrue(policy.isActive(1_500L))
        // input hold ends at 3000ms; idle confirmation requires another 1200ms of quiet.
        assertFalse(policy.isActive(3_200L))
        assertEquals(30, policy.targetFps(3_200L))
        assertEquals(10, policy.targetFps(4_201L))
    }

    @Test
    fun `content changes keep active fps without touch`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 30)
        policy.noteContentChanged(5_000L)
        assertEquals(30, policy.targetFps(5_500L))
        policy.noteContentChanged(5_800L)
        assertEquals(30, policy.targetFps(6_500L))
    }

    @Test
    fun `input boosts immediately from idle`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 30)
        policy.noteInput(1_000L)
        assertEquals(10, policy.targetFps(5_000L))
        policy.noteInput(5_000L)
        assertEquals(30, policy.targetFps(5_000L))
        assertEquals(33L, policy.frameIntervalMs(5_000L))
    }

    @Test
    fun `brief flicker after hold does not drop and re-raise repeatedly`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 30)
        policy.noteInput(1_000L)
        // Still active: target stays 30.
        assertEquals(30, policy.targetFps(2_000L))
        // A content update just before drop resets the idle confirmation timer.
        policy.noteContentChanged(3_100L)
        assertEquals(30, policy.targetFps(3_100L))
        // Content hold ends at 4300; idle confirmation requires another 1200ms of quiet.
        assertEquals(30, policy.targetFps(5_499L))
        // At 5.501s the full hold + idle confirmation window has elapsed -> idle.
        assertEquals(10, policy.targetFps(5_501L))
        // A late single frame right after dropping immediately wakes to 30 and stays there.
        policy.noteContentChanged(5_510L)
        assertEquals(30, policy.targetFps(5_510L))
        assertEquals(30, policy.targetFps(5_600L))
    }

    @Test
    fun `thermal cap limits active and idle fps`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 20, idleFps = 10)
        policy.noteInput(1_000L)
        assertEquals(20, policy.targetFps(1_000L))
        assertEquals(10, policy.targetFps(5_000L))
    }

    @Test
    fun `fixed refresh mode never drops`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 30, adaptive = false)
        assertEquals(30, policy.targetFps(0L))
        assertEquals(30, policy.targetFps(60_000L))
        assertTrue(policy.isActive(60_000L))
    }

    @Test
    fun `transition reports wake only when leaving idle`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 30)
        policy.noteInput(1_000L)
        assertNull(policy.consumeTransition(1_000L))
        val first = policy.consumeTransition(4_201L)
        assertNotNull(first)
        assertFalse(first!!.active)
        assertEquals(10, first.targetFps)
        policy.noteInput(5_000L)
        val wake = policy.consumeTransition(5_000L)
        assertNotNull(wake)
        assertTrue(wake!!.active)
        assertEquals(30, wake.targetFps)
        assertTrue(wake.wokeFromIdle)
        assertNull(policy.consumeTransition(5_100L))
    }

    @Test
    fun `runtime cap update preserves interaction hold and restores on raise`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 30, idleFps = 10)
        policy.noteInput(1_000L)
        assertNull(policy.consumeTransition(1_000L))
        val lower = policy.updateMaxFps(1_100L, 20)
        assertNotNull(lower)
        assertEquals(20, policy.maxFps)
        assertEquals(20, policy.targetFps(1_100L))
        assertEquals(10, policy.targetFps(4_300L))
        val idle = policy.consumeTransition(4_300L)
        assertNotNull(idle)
        assertFalse(idle!!.active)
        val raise = policy.updateMaxFps(4_300L, 30)
        assertNull(raise)
        assertEquals(30, policy.maxFps)
        assertEquals(10, policy.targetFps(4_300L))
        policy.noteInput(4_400L)
        assertEquals(30, policy.targetFps(4_400L))
    }

    @Test
    fun `raising cap after hold expired but before idle confirm does not get stuck between limits`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 30, idleFps = 10)
        policy.noteInput(1_000L)
        assertNull(policy.consumeTransition(1_000L))
        val lower = policy.updateMaxFps(1_050L, 20)
        assertNotNull(lower)
        assertEquals(20, lower!!.targetFps)
        // Hold expires at 3000; at 3200 targetFps keeps returning 20 while idle confirm is pending.
        assertEquals(20, policy.targetFps(3_200L))
        val raise = policy.updateMaxFps(3_250L, 30)
        assertNotNull(raise)
        assertTrue(raise!!.active)
        assertEquals(30, raise.targetFps)
        assertEquals(30, policy.targetFps(3_300L))
        assertEquals(30, policy.targetFps(4_000L))
    }

    @Test
    fun `cap update never exceeds the initial encoder ceiling`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 30, idleFps = 10)
        policy.noteInput(500L)
        assertNull(policy.consumeTransition(1_000L))
        assertEquals(null, policy.updateMaxFps(1_000L, 60))
        assertEquals(30, policy.maxFps)
        assertEquals(20, policy.updateMaxFps(1_000L, 20)!!.targetFps)
    }

    @Test
    fun `idle target clamps to active cap`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 8, idleFps = 10)
        assertEquals(8, policy.idleFps)
        assertEquals(8, policy.targetFps(0L))
    }

    @Test(expected = IllegalArgumentException::class)
    fun `rejects invalid max fps`() {
        AdaptiveRefreshPolicy(maxFps = 0)
    }
}
