package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FpsCapVerificationTest {
    @Test
    fun `24fps request rejects real 29fps output`() {
        // 旧公式 24*1.35+2=34.4 会把 29fps 误判为有效，导致热档降帧迟迟不重建。
        assertTrue(fpsCapIneffective(24, 29.4))
        assertTrue(fpsCapIneffective(24, 27.0))
        assertFalse(fpsCapIneffective(24, 26.8))
    }

    @Test
    fun `20fps request rejects 23fps and accepts 22fps`() {
        assertTrue(fpsCapIneffective(20, 30.1))
        assertTrue(fpsCapIneffective(20, 22.5))
        assertFalse(fpsCapIneffective(20, 22.4))
    }

    @Test
    fun `10fps idle request only rejects clearly higher cadence`() {
        assertFalse(fpsCapIneffective(10, 12.0))
        assertTrue(fpsCapIneffective(10, 12.1))
        assertTrue(fpsCapIneffective(10, 23.5))
    }

    @Test
    fun `missing measurements never trigger`() {
        assertFalse(fpsCapIneffective(20, 0.0))
        assertFalse(fpsCapIneffective(0, 30.0))
        assertFalse(fpsCapIneffective(20, -1.0))
    }
}
