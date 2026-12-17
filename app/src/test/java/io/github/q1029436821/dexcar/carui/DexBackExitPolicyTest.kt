package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexBackExitPolicyTest {
    @Test
    fun `first press is never a close request`() {
        assertFalse(DexBackExitPolicy.isSecondPress(0L, 10_000L))
    }

    @Test
    fun `second press inside window escalates to close check`() {
        assertTrue(DexBackExitPolicy.isSecondPress(10_000L, 10_300L))
        assertTrue(DexBackExitPolicy.isSecondPress(10_000L, 10_900L))
    }

    @Test
    fun `second press outside window is a fresh first press`() {
        assertFalse(DexBackExitPolicy.isSecondPress(10_000L, 10_901L))
    }

    @Test
    fun `clock rollback does not close foreground app`() {
        assertFalse(DexBackExitPolicy.isSecondPress(10_000L, 9_999L))
    }
}
