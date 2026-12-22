package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexScreenPolicyTest {
    @Test fun firstPowerPressHidesLockscreenBeforeWake() {
        assertEquals(
            DexScreenPolicy.BeforeWake.HIDE_FOR_LOCK,
            DexScreenPolicy.beforeWake(screenOffEvent = true, hidden = false, keyguardShowing = false),
        )
        assertEquals(
            DexScreenPolicy.BeforeWake.HIDE_FOR_LOCK,
            DexScreenPolicy.beforeWake(screenOffEvent = true, hidden = false, keyguardShowing = true),
        )
    }

    @Test fun secondPowerPressOnHiddenSecureLockShowsLockScreenForUnlock() {
        // 已隐藏的锁屏再次熄屏，且系统休眠原因明确是电源键：恢复原亮度唤醒锁屏。
        assertEquals(
            DexScreenPolicy.BeforeWake.SHOW_FOR_UNLOCK,
            DexScreenPolicy.beforeWake(
                screenOffEvent = true, hidden = true, keyguardShowing = true,
                powerKeySleep = true,
            ),
        )
    }

    @Test fun timeoutOrTouchDrivenInactiveKeepsScreenHidden() {
        // 自动息屏/超时/Doze 没带电源键原因，即使 SCREEN_OFF 或 interactive=false 也必须保持隐藏。
        assertEquals(
            DexScreenPolicy.BeforeWake.HIDE_FOR_LOCK,
            DexScreenPolicy.beforeWake(screenOffEvent = true, hidden = true, keyguardShowing = true),
        )
        assertEquals(
            DexScreenPolicy.BeforeWake.HIDE_FOR_LOCK,
            DexScreenPolicy.beforeWake(
                screenOffEvent = false, hidden = true, keyguardShowing = true,
                interactive = false, withinGrace = false,
            ),
        )
    }

    @Test fun staleScreenOffAfterSelfWakeKeepsScreenHidden() {
        assertEquals(
            DexScreenPolicy.BeforeWake.HIDE_FOR_LOCK,
            DexScreenPolicy.beforeWake(
                screenOffEvent = true, hidden = true, keyguardShowing = true,
                interactive = true, withinGrace = false, powerKeySleep = true,
            ),
        )
    }

    @Test fun wakeGraceWindowSuppressesStaleInactiveEvents() {
        assertEquals(
            DexScreenPolicy.BeforeWake.HIDE_FOR_LOCK,
            DexScreenPolicy.beforeWake(
                screenOffEvent = true, hidden = true, keyguardShowing = true,
                interactive = false, withinGrace = true, powerKeySleep = true,
            ),
        )
    }

    @Test fun explicitPowerKeyReasonRecognizedFromPowerDump() {
        assertTrue(DexScreenPolicy.explicitPowerKeySleep("mLastSleepReason=Power button\n"))
        assertTrue(DexScreenPolicy.explicitPowerKeySleep("mLastSleepReason=POWER_BUTTON (1)\n"))
        assertFalse(DexScreenPolicy.explicitPowerKeySleep("mLastSleepReason=Timeout\n"))
        assertFalse(DexScreenPolicy.explicitPowerKeySleep("mLastSleepReason=Application\n"))
        assertFalse(DexScreenPolicy.explicitPowerKeySleep("mWakefulness=Awake\n"))
        assertFalse(DexScreenPolicy.explicitPowerKeySleep(""))
    }

    @Test fun settledUnlockRequirementBlocksWakeTransient() {
        assertFalse(DexScreenPolicy.shouldRestoreForUse(
            interactive = true, keyguardShowing = false, deviceLocked = false, hidden = true,
            settled = false,
        ))
    }

    @Test fun restoreOnlyWhenInteractiveAndReallyUnlocked() {
        assertTrue(DexScreenPolicy.shouldRestoreForUse(
            interactive = true, keyguardShowing = false, deviceLocked = false, hidden = true,
        ))
        assertFalse(DexScreenPolicy.shouldRestoreForUse(
            interactive = false, keyguardShowing = false, deviceLocked = false, hidden = true,
        ))
        assertFalse(DexScreenPolicy.shouldRestoreForUse(
            interactive = true, keyguardShowing = true, deviceLocked = true, hidden = true,
        ))
        assertFalse(DexScreenPolicy.shouldRestoreForUse(
            interactive = true, keyguardShowing = false, deviceLocked = false, hidden = false,
        ))
    }
}
