package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexLockStatusBarPolicyTest {
    @Test fun showsAsSoonAsPhoneLocks() {
        assertTrue(DexLockStatusBarPolicy.nextVisible(
            currentlyVisible = false, projectionActive = true, displayId = 11,
            keyguardShowing = true, deviceLocked = true, settledUnlocked = false,
        ))
    }

    @Test fun staysVisibleDuringUnlockTransient() {
        assertTrue(DexLockStatusBarPolicy.nextVisible(
            currentlyVisible = true, projectionActive = true, displayId = 11,
            keyguardShowing = false, deviceLocked = false, settledUnlocked = false,
        ))
    }

    @Test fun hidesOnlyAfterUnlockSettles() {
        assertFalse(DexLockStatusBarPolicy.nextVisible(
            currentlyVisible = true, projectionActive = true, displayId = 11,
            keyguardShowing = false, deviceLocked = false, settledUnlocked = true,
        ))
    }

    @Test fun hidesWhenProjectionStops() {
        assertFalse(DexLockStatusBarPolicy.nextVisible(
            currentlyVisible = true, projectionActive = false, displayId = 11,
            keyguardShowing = true, deviceLocked = true, settledUnlocked = false,
        ))
    }

    @Test fun hidesForInvalidDisplay() {
        assertFalse(DexLockStatusBarPolicy.nextVisible(
            currentlyVisible = true, projectionActive = true, displayId = 0,
            keyguardShowing = true, deviceLocked = true, settledUnlocked = false,
        ))
    }

    @Test fun doesNotShowOnUnlockedSession() {
        assertFalse(DexLockStatusBarPolicy.nextVisible(
            currentlyVisible = false, projectionActive = true, displayId = 11,
            keyguardShowing = false, deviceLocked = false, settledUnlocked = true,
        ))
    }
}
