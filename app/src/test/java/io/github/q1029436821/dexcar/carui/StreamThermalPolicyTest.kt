package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StreamThermalPolicyTest {
    @Test fun normalAndLightThermalStatesKeepConfiguredRate() {
        listOf(0, 1, -1).forEach { status ->
            val tuning = StreamThermalPolicy.tuningFor(status)
            assertEquals(0, tuning.level)
            assertNull(tuning.fpsCap)
            assertEquals(1.0, tuning.bitrateScale, 0.0001)
            assertEquals(60, tuning.applyFps(60))
        }
    }

    @Test fun escalatingThermalStatesStepDownFpsAndBitrate() {
        val moderate = StreamThermalPolicy.tuningFor(2)
        assertEquals(30, moderate.applyFps(60))
        assertEquals(24, moderate.applyFps(24))
        assertEquals(0.75, moderate.bitrateScale, 0.0001)

        val severe = StreamThermalPolicy.tuningFor(3)
        assertEquals(24, severe.applyFps(60))
        assertEquals(24, severe.applyFps(30))
        assertEquals(0.65, severe.bitrateScale, 0.0001)

        val critical = StreamThermalPolicy.tuningFor(4)
        assertEquals(20, critical.applyFps(60))
        assertEquals(0.45, critical.bitrateScale, 0.0001)
        assertEquals(critical, StreamThermalPolicy.tuningFor(6))
        assertTrue(critical.level > severe.level && severe.level > moderate.level)
    }

    @Test fun autoRefreshUses120OnlyWhenReceiverDeclaresIt() {
        assertEquals(60, StreamThermalPolicy.effectiveDexFps(120, null))
        assertEquals(120, StreamThermalPolicy.effectiveDexFps(120, 120))
        assertEquals(60, StreamThermalPolicy.effectiveDexFps(120, 60))
        assertEquals(30, StreamThermalPolicy.effectiveDexFps(120, 30))
        assertEquals(90, StreamThermalPolicy.effectiveDexFps(120, 90))
        assertEquals(15, StreamThermalPolicy.effectiveDexFps(120, 15))
    }

    @Test fun dexActiveFpsIsCappedAt30AndFollowsReceiverAndThermal() {
        assertEquals(30, StreamThermalPolicy.dexActiveFps(120, null, lowPower = false, thermalStatus = 0))
        assertEquals(30, StreamThermalPolicy.dexActiveFps(120, 60, lowPower = false, thermalStatus = 0))
        assertEquals(24, StreamThermalPolicy.dexActiveFps(120, 60, lowPower = false, thermalStatus = 3))
        assertEquals(20, StreamThermalPolicy.dexActiveFps(120, 60, lowPower = false, thermalStatus = 4))
        assertEquals(15, StreamThermalPolicy.dexActiveFps(120, 15, lowPower = false, thermalStatus = 0))
        assertEquals(20, StreamThermalPolicy.dexActiveFps(120, 60, lowPower = true, thermalStatus = 0))
    }

    @Test fun fixedRefreshRespectsReceiverCap() {
        assertEquals(30, StreamThermalPolicy.effectiveDexFps(30, null))
        assertEquals(30, StreamThermalPolicy.effectiveDexFps(30, 60))
        assertEquals(60, StreamThermalPolicy.effectiveDexFps(60, null))
        assertEquals(30, StreamThermalPolicy.effectiveDexFps(60, 30))
        assertEquals(60, StreamThermalPolicy.effectiveDexFps(60, 120))
    }

    @Test fun chargingGuardStepsDownBeforeHardwareCritical() {
        val none = ThermalGuardContext(charging = false, batteryTempC = 35f)
        assertEquals(StreamThermalPolicy.tuningFor(0), StreamThermalPolicy.tuningFor(0, none))

        val warmCharge = ThermalGuardContext(charging = true, batteryTempC = 38.8f)
        val warm = StreamThermalPolicy.tuningFor(0, warmCharge)
        assertEquals(1, warm.level)
        assertEquals(24, warm.fpsCap)
        assertEquals(0.60, warm.bitrateScale, 0.0001)
        assertEquals(24, StreamThermalPolicy.dexActiveFps(120, null, false, 0, warmCharge))

        val moderate = StreamThermalPolicy.tuningFor(1, ThermalGuardContext(true, 40.2f))
        assertEquals(20, moderate.fpsCap)
        assertEquals(0.48, moderate.bitrateScale, 0.0001)

        val severe = StreamThermalPolicy.tuningFor(2, ThermalGuardContext(true, 42.5f))
        assertEquals(18, severe.fpsCap)
        assertEquals(0.36, severe.bitrateScale, 0.0001)

        val critical = StreamThermalPolicy.tuningFor(0, ThermalGuardContext(true, 44.5f))
        assertEquals(15, critical.fpsCap)
        assertEquals(0.25, critical.bitrateScale, 0.0001)
        assertTrue(critical.level > severe.level && severe.level > moderate.level)
    }

    @Test fun hotBatteryTriggersGuardEvenWhenNotCharging() {
        val hot = ThermalGuardContext(charging = false, batteryTempC = 41f)
        assertEquals(20, StreamThermalPolicy.tuningFor(0, hot).fpsCap)
        assertEquals(0.48, StreamThermalPolicy.tuningFor(0, hot).bitrateScale, 0.0001)
    }

    @Test fun chargingWithoutHeatDoesNotChangeExistingTuning() {
        val chargingCool = ThermalGuardContext(charging = true, batteryTempC = 34f)
        // 硬件未报温升时照常；
        assertEquals(StreamThermalPolicy.tuningFor(0), StreamThermalPolicy.tuningFor(0, chargingCool))
        // 硬件一旦报 moderate 且正在充电，提前进入 20fps/0.48 保护档。
        val guarded = StreamThermalPolicy.tuningFor(2, chargingCool)
        assertEquals(20, guarded.fpsCap)
        assertEquals(0.48, guarded.bitrateScale, 0.0001)
    }

    @Test fun chargingEscalatesExistingHardwareThermalLevel() {
        // 硬件 severe(3) 且充电：不能停留在 24fps/0.65，要进入 18fps/0.36 保护档
        val guard = StreamThermalPolicy.tuningFor(3, ThermalGuardContext(charging = true, batteryTempC = 37f))
        assertEquals(4, guard.level)
        assertEquals(18, guard.fpsCap)
        assertEquals(0.36, guard.bitrateScale, 0.0001)
        val critical = StreamThermalPolicy.tuningFor(4, ThermalGuardContext(charging = true, batteryTempC = 37f))
        assertEquals(15, critical.fpsCap)
        assertEquals(0.25, critical.bitrateScale, 0.0001)
    }
}
