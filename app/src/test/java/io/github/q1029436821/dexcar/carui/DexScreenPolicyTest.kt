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
        // 已隐藏的锁屏再次熄屏：用户按电源键希望看到锁屏并解锁，应先恢复原亮度再唤醒。
        assertEquals(
            DexScreenPolicy.BeforeWake.SHOW_FOR_UNLOCK,
            DexScreenPolicy.beforeWake(screenOffEvent = true, hidden = true, keyguardShowing = true),
        )
    }

    @Test fun inactiveRetryStillHidesWhenAlreadyHidden() {
        assertEquals(
            DexScreenPolicy.BeforeWake.HIDE_FOR_LOCK,
            DexScreenPolicy.beforeWake(screenOffEvent = false, hidden = true, keyguardShowing = true),
        )
    }

    @Test fun staleScreenOffAfterSelfWakeKeepsScreenHidden() {
        // 实测日志：首次熄屏 hideForLock 后紧接着发出 WAKEUP，旧 SCREEN_OFF 广播才到达，
        // 此时系统已经 interactive=true；不能把它当成第二次按电源键而恢复亮度/释放 WakeLock。
        assertEquals(
            DexScreenPolicy.BeforeWake.HIDE_FOR_LOCK,
            DexScreenPolicy.beforeWake(
                screenOffEvent = true, hidden = true, keyguardShowing = true,
                interactive = true, withinGrace = false,
            ),
        )
    }

    @Test fun wakeGraceWindowSuppressesStaleInactiveEvents() {
        assertEquals(
            DexScreenPolicy.BeforeWake.HIDE_FOR_LOCK,
            DexScreenPolicy.beforeWake(
                screenOffEvent = true, hidden = true, keyguardShowing = true,
                interactive = false, withinGrace = true,
            ),
        )
    }

    @Test fun inactiveStateWithoutScreenOffBroadcastRequestsUnlockAfterGrace() {
        // state_changed(interactive=false) 可能先于 SCREEN_OFF 广播被监控看到；宽限期结束后
        // 已隐藏的锁屏变成非 interactive，只能是用户再次按电源键，应恢复亮度再唤醒。
        assertEquals(
            DexScreenPolicy.BeforeWake.SHOW_FOR_UNLOCK,
            DexScreenPolicy.beforeWake(
                screenOffEvent = false, hidden = true, keyguardShowing = true,
                interactive = false, withinGrace = false,
            ),
        )
    }

    @Test fun settledUnlockRequirementBlocksWakeTransient() {
        // WAKEUP 与 keyguard 状态更新之间存在短暂窗口；未稳定前不能恢复亮度。
        assertFalse(DexScreenPolicy.shouldRestoreForUse(
            interactive = true, keyguardShowing = false, deviceLocked = false, hidden = true,
            settled = false,
        ))
    }

    @Test fun restoreOnlyWhenInteractiveAndReallyUnlocked() {
        assertTrue(DexScreenPolicy.shouldRestoreForUse(
            interactive = true, keyguardShowing = false, deviceLocked = false, hidden = true,
        ))
        // 熄屏事件到达瞬间 keyguard 可能还没更新，interactive=false 时绝不能当作已解锁。
        assertFalse(DexScreenPolicy.shouldRestoreForUse(
            interactive = false, keyguardShowing = false, deviceLocked = false, hidden = true,
        ))
        // 锁屏界面仍显示时保持隐藏，避免未解锁就闪亮锁屏。
        assertFalse(DexScreenPolicy.shouldRestoreForUse(
            interactive = true, keyguardShowing = true, deviceLocked = true, hidden = true,
        ))
        assertFalse(DexScreenPolicy.shouldRestoreForUse(
            interactive = true, keyguardShowing = false, deviceLocked = false, hidden = false,
        ))
    }
}