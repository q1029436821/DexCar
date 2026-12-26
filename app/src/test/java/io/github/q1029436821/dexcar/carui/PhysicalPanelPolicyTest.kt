package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhysicalPanelPolicyTest {
    @Test fun projectionOffWaitsForResultAndRetriesWithBackoff() {
        val p = PhysicalPanelPolicy(retryIntervalMs = 5_000L, maxOffAttempts = 3)
        assertEquals(PhysicalPanelPolicy.Action.POWER_OFF, p.requestProjectionOff(1_000L))
        assertEquals(PhysicalPanelPolicy.Action.NONE, p.requestProjectionOff(1_500L))
        p.onPowerOffResult(false)
        assertEquals(PhysicalPanelPolicy.Action.NONE, p.requestProjectionOff(5_999L))
        assertEquals(PhysicalPanelPolicy.Action.POWER_OFF, p.requestProjectionOff(6_000L))
        p.onPowerOffResult(false)
        assertEquals(PhysicalPanelPolicy.Action.POWER_OFF, p.requestProjectionOff(11_000L))
        p.onPowerOffResult(false)
        assertEquals(PhysicalPanelPolicy.Action.NONE, p.requestProjectionOff(100_000L))
        assertTrue(p.fallbackToSystemSleep())
        assertEquals(PhysicalPanelPolicy.State.IDLE, p.state)
    }

    @Test fun successfulOffEntersProjectionOffAndStopsRetrying() {
        val p = PhysicalPanelPolicy()
        assertEquals(PhysicalPanelPolicy.Action.POWER_OFF, p.requestProjectionOff(1_000L))
        p.onPowerOffResult(true)
        assertEquals(PhysicalPanelPolicy.State.PROJECTION_OFF, p.state)
        assertEquals(PhysicalPanelPolicy.Action.NONE, p.requestProjectionOff(100_000L))
        assertFalse(p.fallbackToSystemSleep())
    }

    @Test fun userAwakeAndLockCycle() {
        val p = PhysicalPanelPolicy()
        assertEquals(PhysicalPanelPolicy.Action.POWER_OFF, p.requestProjectionOff(1_000L))
        p.onPowerOffResult(true)
        assertEquals(PhysicalPanelPolicy.Action.NONE, p.onUserScreenOff())
        assertEquals(PhysicalPanelPolicy.Action.POWER_ON, p.onUserAwake())
        p.onPowerOnResult(true, userVisible = true)
        assertEquals(PhysicalPanelPolicy.State.USER_VISIBLE, p.state)
        assertEquals(PhysicalPanelPolicy.Action.POWER_OFF, p.onUserScreenOff())
        p.onPowerOffResult(true)
        assertEquals(PhysicalPanelPolicy.State.PROJECTION_OFF, p.state)
        assertEquals(PhysicalPanelPolicy.Action.NONE, p.onUserScreenOff())
    }

    @Test fun failedPowerOnLeavesStateAllowingRetry() {
        val p = PhysicalPanelPolicy()
        p.requestProjectionOff(1_000L)
        p.onPowerOffResult(true)
        assertEquals(PhysicalPanelPolicy.Action.POWER_ON, p.onUserAwake())
        p.onPowerOnResult(false, userVisible = true)
        assertEquals(PhysicalPanelPolicy.State.PROJECTION_OFF, p.state)
        assertEquals(PhysicalPanelPolicy.Action.POWER_ON, p.onUserAwake())
    }

    @Test fun stopRestoresOnlyWhenPanelWasPoweredOffByUs() {
        val p = PhysicalPanelPolicy()
        assertEquals(PhysicalPanelPolicy.Action.NONE, p.requestRestoreOnStop())
        p.requestProjectionOff(1_000L)
        p.onPowerOffResult(true)
        assertEquals(PhysicalPanelPolicy.Action.POWER_ON, p.requestRestoreOnStop())
        // 并发/重入退出请求必须幂等返回 NONE
        assertEquals(PhysicalPanelPolicy.Action.NONE, p.requestRestoreOnStop())
        // 恢复失败后应允许重试
        p.onRestoreResult(false)
        assertEquals(PhysicalPanelPolicy.State.PROJECTION_OFF, p.state)
        assertEquals(PhysicalPanelPolicy.Action.POWER_ON, p.requestRestoreOnStop())
        p.onRestoreResult(true)
        assertEquals(PhysicalPanelPolicy.State.IDLE, p.state)
        assertEquals(PhysicalPanelPolicy.Action.NONE, p.requestRestoreOnStop())
    }

    @Test fun resetClearsFallbackForNextSession() {
        val p = PhysicalPanelPolicy(retryIntervalMs = 1L, maxOffAttempts = 1)
        p.requestProjectionOff(0L)
        p.onPowerOffResult(false)
        assertTrue(p.fallbackToSystemSleep())
        p.reset()
        assertFalse(p.fallbackToSystemSleep())
        assertEquals(PhysicalPanelPolicy.Action.POWER_OFF, p.requestProjectionOff(10L))
    }
}
