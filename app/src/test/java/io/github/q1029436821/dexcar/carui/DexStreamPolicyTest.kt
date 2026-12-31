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

    @Test fun peakGuardToleratesSingleStartupBurstAndNeverPermanentlyLowers() {
        val guard = DexStreamPolicy.PeakBitrateGuard(6_500.0, 3_000_000)
        // 启动首秒 7924kbps 尖峰：只有一个样本，不降码率。
        assertEquals(null, guard.onMeasure(0, 6_500_000, 7_924.0))
        // 1 秒统计的正常抖动 6520kbps 在 2% 容差内，不降。
        assertEquals(null, guard.onMeasure(1_000, 6_500_000, 6_520.0))
        assertEquals(null, guard.onMeasure(2_000, 6_500_000, 6_555.0))
        // 没有超限样本，永远不会自己降码率。
        assertEquals(null, guard.onMeasure(3_000, 6_500_000, 6_500.0))
    }

    @Test fun peakGuardCutsGentlyOnlyAfterTwoConsecutiveOverLimitSamples() {
        val guard = DexStreamPolicy.PeakBitrateGuard(6_500.0, 3_000_000)
        // 首次超限只记录，不施加调整。
        assertEquals(null, guard.onMeasure(0, 6_500_000, 8_200.0))
        // 连续第二个新样本超限才温和下调：超 1700kbps -> 降 1000kbps 封顶。
        assertEquals(5_500_000, guard.onMeasure(1_000, 6_500_000, 8_200.0))
        // 已到下限或超限未达连续两次时不调整。
        assertEquals(null, guard.onMeasure(2_000, 3_000_000, 9_000.0))
        assertEquals(null, guard.onMeasure(3_000, 3_000_000, 9_000.0))
    }

    @Test fun peakGuardRecoversOnlyWhatItCutAndResetsOnExternalChange() {
        val guard = DexStreamPolicy.PeakBitrateGuard(6_500.0, 3_000_000)
        assertEquals(null, guard.onMeasure(0, 6_500_000, 7_500.0))
        assertEquals(5_700_000, guard.onMeasure(1_000, 6_500_000, 7_500.0))
        // 稳定 15 秒后才开始回收，每次最多回收剩余额度的一半或 200kbps。
        assertEquals(null, guard.onMeasure(2_000, 5_700_000, 5_690.0))
        assertEquals(null, guard.onMeasure(16_000, 5_700_000, 5_700.0))
        val restored = guard.onMeasure(17_000, 5_700_000, 5_700.0)!!
        assertEquals(6_100_000, restored)
        val restoredAgain = guard.onMeasure(33_000, restored, restored / 1000.0)!!
        assertEquals(6_300_000, restoredAgain)
        val restoredFinal = guard.onMeasure(49_000, restoredAgain, restoredAgain / 1000.0)!!
        assertEquals(6_500_000, restoredFinal)
        assertEquals(null, guard.onMeasure(65_000, restoredFinal, restoredFinal / 1000.0))

        val abr = DexStreamPolicy.PeakBitrateGuard(6_500.0, 3_000_000)
        assertEquals(null, abr.onMeasure(0, 6_500_000, 7_500.0))
        assertEquals(5_700_000, abr.onMeasure(1_000, 6_500_000, 7_500.0))
        abr.resetRecovery()
        assertEquals(null, abr.onMeasure(30_000, 5_700_000, 5_700.0))
        assertEquals(null, abr.onMeasure(60_000, 5_700_000, 5_700.0))
    }
}