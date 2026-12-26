package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Test

class DexStreamPolicyTest {
    @Test fun bitrate720pIsCappedAtSixPointFiveMegabits() {
        assertEquals(6_500_000, DexStreamPolicy.dexBaseBitrate(1280, 720, 30))
        assertEquals(6_500_000, DexStreamPolicy.dexBaseBitrate(1280, 720, 60))
        assertEquals(3_000_000, DexStreamPolicy.BITRATE_720P_MIN)
        assertEquals(6_500_000, DexStreamPolicy.BITRATE_720P_MAX)
    }
    @Test fun followsReceiverDeclaredMaxFpsWithinSteadyCap() {
        assertEquals(30, DexStreamPolicy.dexActiveFps(120, 30, lowPower = false))
        assertEquals(30, DexStreamPolicy.dexActiveFps(120, 60, lowPower = false))
        assertEquals(30, DexStreamPolicy.dexActiveFps(120, 90, lowPower = false))
        assertEquals(30, DexStreamPolicy.dexActiveFps(120, 120, lowPower = false))
        assertEquals(30, DexStreamPolicy.dexActiveFps(120, null, lowPower = false))
        // 用户显式切 60FPS 高刷时恢复跟随车机声明上限（仍不超过 60）。
        assertEquals(60, DexStreamPolicy.dexActiveFps(120, 60, lowPower = false, steadyFpsCap = 60))
        assertEquals(60, DexStreamPolicy.dexActiveFps(120, 90, lowPower = false, steadyFpsCap = 60))
        assertEquals(30, DexStreamPolicy.dexActiveFps(120, 30, lowPower = false, steadyFpsCap = 60))
    }

    @Test fun fixedRefreshRespectsReceiverCap() {
        assertEquals(30, DexStreamPolicy.effectiveDexFps(30, null))
        assertEquals(30, DexStreamPolicy.effectiveDexFps(30, 60))
        assertEquals(60, DexStreamPolicy.effectiveDexFps(60, null))
        assertEquals(30, DexStreamPolicy.effectiveDexFps(60, 30))
        assertEquals(60, DexStreamPolicy.effectiveDexFps(60, 120))
        assertEquals(15, DexStreamPolicy.effectiveDexFps(120, 15))
    }

    @Test fun manualLowPowerStillCapsAtTwenty() {
        assertEquals(20, DexStreamPolicy.dexActiveFps(120, 60, lowPower = true))
        assertEquals(20, DexStreamPolicy.dexActiveFps(120, 30, lowPower = true))
        assertEquals(15, DexStreamPolicy.dexActiveFps(120, 15, lowPower = true))
    }

    @Test fun invalidValuesStayInSafeRange() {
        assertEquals(1, DexStreamPolicy.dexActiveFps(120, 0, lowPower = false))
        assertEquals(1, DexStreamPolicy.dexActiveFps(120, -1, lowPower = false))
        assertEquals(60, DexStreamPolicy.dexActiveFps(120, 240, lowPower = false, steadyFpsCap = 60))
        assertEquals(30, DexStreamPolicy.dexActiveFps(120, 240, lowPower = false))
    }
}