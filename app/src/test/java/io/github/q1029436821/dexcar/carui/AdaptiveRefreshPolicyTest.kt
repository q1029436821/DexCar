package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveRefreshPolicyTest {
    @Test
    fun `static desktop drops to idle fps after hold window`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 60)
        policy.noteInput(1_000L)
        policy.noteContentChanged(1_000L)
        assertEquals(60, policy.targetFps(1_500L))
        assertTrue(policy.isActive(1_500L))
        assertEquals(1, policy.targetFps(1_000L + 1_200L + 1L))
        assertFalse(policy.isActive(1_000L + 1_200L + 1L))
    }

    @Test
    fun `content changes keep max fps without touch`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 60)
        policy.noteContentChanged(5_000L)
        assertEquals(60, policy.targetFps(5_500L))
        policy.noteContentChanged(5_800L)
        assertEquals(60, policy.targetFps(6_500L))
    }

    @Test
    fun `input boosts immediately from idle`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 60)
        policy.noteInput(1_000L)
        assertEquals(1, policy.targetFps(5_000L))
        policy.noteInput(5_000L)
        assertEquals(60, policy.targetFps(5_000L))
        assertEquals(16L, policy.frameIntervalMs(5_000L))
    }

    @Test
    fun `thermal cap limits active and idle fps`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 20)
        policy.noteInput(1_000L)
        assertEquals(20, policy.targetFps(1_000L))
        assertEquals(1, policy.targetFps(5_000L))
    }

    @Test
    fun `fixed refresh mode never drops`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 60, adaptive = false)
        assertEquals(60, policy.targetFps(0L))
        assertEquals(60, policy.targetFps(60_000L))
        assertTrue(policy.isActive(60_000L))
    }

    @Test
    fun `transition reports wake only when leaving idle`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 60)
        policy.noteInput(1_000L)
        assertNull(policy.consumeTransition(1_000L))
        val first = policy.consumeTransition(2_500L)
        assertNotNull(first)
        assertFalse(first!!.active)
        assertEquals(1, first.targetFps)
        policy.noteInput(3_000L)
        val wake = policy.consumeTransition(3_000L)
        assertNotNull(wake)
        assertTrue(wake!!.active)
        assertEquals(60, wake.targetFps)
        assertTrue(wake.wokeFromIdle)
        assertNull(policy.consumeTransition(3_100L))
    }

    @Test
    fun `runtime cap update preserves interaction hold and restores on raise`() {
        val policy = AdaptiveRefreshPolicy(maxFps = 60, idleFps = 10)
        policy.noteInput(1_000L)
        assertNull(policy.consumeTransition(1_000L))
        val lower = policy.updateMaxFps(1_100L, 30)
        assertNotNull(lower)
        assertEquals(30, policy.maxFps)
        assertEquals(30, policy.targetFps(1_100L))
        assertEquals(10, policy.targetFps(3_000L))
        val raise = policy.updateMaxFps(3_000L, 60)
        assertNotNull(raise)
        assertEquals(60, policy.maxFps)
        assertEquals(10, policy.targetFps(3_000L))
        policy.noteInput(3_100L)
        assertEquals(60, policy.targetFps(3_100L))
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

    @Test(expected = IllegalArgumentException::class)
    fun `rejects invalid max fps`() {
        AdaptiveRefreshPolicy(maxFps = 0)
    }
}
