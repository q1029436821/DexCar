package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexStaleRecoveryTest {
    @Test
    fun `stale recovery requires shizuku and an idle session`() {
        assertTrue(DexStaleRecovery.shouldRecover(ready = true, hasSession = false, casting = false))
        assertFalse(DexStaleRecovery.shouldRecover(ready = false, hasSession = false, casting = false))
        assertFalse(DexStaleRecovery.shouldRecover(ready = true, hasSession = true, casting = false))
        assertFalse(DexStaleRecovery.shouldRecover(ready = true, hasSession = false, casting = true))
    }
}