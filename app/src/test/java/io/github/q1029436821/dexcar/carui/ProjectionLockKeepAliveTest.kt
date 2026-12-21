package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProjectionLockKeepAliveTest {
    @Test fun wakesOnScreenOffEvenWhenThePhoneIsSecurelyLocked() {
        val keepAlive = ProjectionLockKeepAlive(retryIntervalMs = 1_200L)
        // 安全锁屏下 keyguard 仍为 locked=true，但保活必须照常唤醒框架，不能抢解锁。
        assertTrue(keepAlive.shouldWake(
            now = 1_000,
            screenCycle = 3,
            screenOffEvent = true,
            running = true,
            mainAlive = true,
            interactive = false,
            displayAwake = false,
        ))
        keepAlive.noteWake(1_000, 3, screenOffEvent = true)
        assertFalse(keepAlive.shouldWake(1_200, 3, true, true, true, false, false))
        assertFalse(keepAlive.shouldWake(1_200, 3, false, true, true, true, true))
    }

    @Test fun retriesIfWakeDidNotMakeTheDisplayAwake() {
        val keepAlive = ProjectionLockKeepAlive(retryIntervalMs = 1_200L)
        assertTrue(keepAlive.shouldWake(100, 1, true, true, true, false, false))
        keepAlive.noteWake(100, 1, true)
        assertFalse(keepAlive.shouldWake(500, 1, false, true, true, false, false))
        assertTrue(keepAlive.shouldWake(1_300, 1, false, true, true, false, false))
        keepAlive.noteWake(1_300, 1, false)
        assertTrue(keepAlive.shouldWake(2_500, 1, false, true, true, false, true))
    }

    @Test fun newScreenOffCycleRetriesImmediately() {
        val keepAlive = ProjectionLockKeepAlive(retryIntervalMs = 10_000L)
        keepAlive.noteWake(100, 1, true)
        // 用户又按了一次电源键：新的熄屏周期不能被上一周期的节流挡住。
        assertTrue(keepAlive.shouldWake(200, 2, true, true, true, false, true))
    }

    @Test fun staleScreenOffEventAfterSelfWakeIsIgnoredWhileInteractive() {
        val keepAlive = ProjectionLockKeepAlive(retryIntervalMs = 10_000L)
        keepAlive.noteWake(100, 1, true)
        // 自己 WAKEUP 生效后，滞后到达的 SCREEN_OFF 广播带新周期但屏幕已亮：不能再发 WAKEUP。
        assertFalse(keepAlive.shouldWake(150, 2, true, true, true, true, true))
    }

    @Test fun neverWakesWhenStoppedOrShizukuIsDown() {
        val keepAlive = ProjectionLockKeepAlive()
        assertFalse(keepAlive.shouldWake(100, 1, true, false, true, false, false))
        assertFalse(keepAlive.shouldWake(100, 1, true, true, false, false, false))
        assertFalse(keepAlive.shouldWake(2_000, 1, false, false, true, false, false))
    }

    @Test fun interactiveAwakeDisplayIsLeftAlone() {
        val keepAlive = ProjectionLockKeepAlive()
        assertFalse(keepAlive.shouldWake(100, 1, false, true, true, true, true))
    }
}