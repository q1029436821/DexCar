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
        assertEquals(30, StreamThermalPolicy.dexActiveFps(120, 60, lowPower = true, thermalStatus = 0))
    }

    @Test fun fixedRefreshRespectsReceiverCap() {
        assertEquals(30, StreamThermalPolicy.effectiveDexFps(30, null))
        assertEquals(30, StreamThermalPolicy.effectiveDexFps(30, 60))
        assertEquals(60, StreamThermalPolicy.effectiveDexFps(60, null))
        assertEquals(30, StreamThermalPolicy.effectiveDexFps(60, 30))
        assertEquals(60, StreamThermalPolicy.effectiveDexFps(60, 120))
    }
}