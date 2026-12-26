package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexLockTaskbarPolicyTest {
    @Test fun lockShowsTaskbarEvenBeforeKeyguardSettles() {
        assertTrue(DexLockTaskbarPolicy.nextVisible(
            currentlyVisible = false,
            projectionActive = true,
            displayId = 7,
            keyguardShowing = true,
            deviceLocked = true,
            interactive = true,
            settledUnlocked = false,
        ))
        // 电源键熄屏瞬间 keyguard 可能还没置位，interactive=false 也要显示。
        assertTrue(DexLockTaskbarPolicy.nextVisible(
            currentlyVisible = false,
            projectionActive = true,
            displayId = 7,
            keyguardShowing = false,
            deviceLocked = false,
            interactive = false,
            settledUnlocked = false,
        ))
    }

    @Test fun settledUnlockHidesTaskbarAndReturnsNativeBar() {
        assertFalse(DexLockTaskbarPolicy.nextVisible(
            currentlyVisible = true,
            projectionActive = true,
            displayId = 7,
            keyguardShowing = false,
            deviceLocked = false,
            interactive = true,
            settledUnlocked = true,
        ))
    }

    @Test fun transientUnlockKeepsCurrentVisibility() {
        assertTrue(DexLockTaskbarPolicy.nextVisible(
            currentlyVisible = true,
            projectionActive = true,
            displayId = 7,
            keyguardShowing = false,
            deviceLocked = false,
            interactive = true,
            settledUnlocked = false,
        ))
        assertFalse(DexLockTaskbarPolicy.nextVisible(
            currentlyVisible = false,
            projectionActive = true,
            displayId = 7,
            keyguardShowing = false,
            deviceLocked = false,
            interactive = true,
            settledUnlocked = false,
        ))
    }

    @Test fun inactiveProjectionOrInvalidDisplayAlwaysHides() {
        listOf(
            Triple(false, 7, true),
            Triple(true, 0, true),
            Triple(true, -1, true),
        ).forEach { (active, display, _) ->
            assertFalse(DexLockTaskbarPolicy.nextVisible(
                currentlyVisible = true,
                projectionActive = active,
                displayId = display,
                keyguardShowing = true,
                deviceLocked = true,
                interactive = false,
                settledUnlocked = false,
            ))
        }
    }

    @Test fun desktopWithNativeNavBarStillKeepsLockTaskbarWhileLocked() {
        // 锁屏瞬间原生栏的导航条窗口可能还在 dump 里，不能因此收起补位栏。
        assertTrue(DexLockTaskbarPolicy.nextVisible(
            currentlyVisible = true,
            projectionActive = true,
            displayId = 6,
            keyguardShowing = true,
            deviceLocked = true,
            interactive = true,
            settledUnlocked = false,
            desktopVisible = true,
            nativeNavBarVisible = true,
        ))
        assertTrue(DexLockTaskbarPolicy.nextVisible(
            currentlyVisible = false,
            projectionActive = true,
            displayId = 6,
            keyguardShowing = false,
            deviceLocked = false,
            interactive = false,
            settledUnlocked = false,
            desktopVisible = true,
            nativeNavBarVisible = true,
        ))
    }

    @Test fun unlockedDesktopWithVisibleNativeNavBarHidesFallback() {
        assertFalse(DexLockTaskbarPolicy.nextVisible(
            currentlyVisible = true,
            projectionActive = true,
            displayId = 6,
            keyguardShowing = false,
            deviceLocked = false,
            interactive = true,
            settledUnlocked = false,
            desktopVisible = true,
            nativeNavBarVisible = true,
        ))
    }

    @Test fun desktopWithoutVisibleNativeNavBarKeepsLockTaskbarAsFallback() {
        assertTrue(DexLockTaskbarPolicy.nextVisible(
            currentlyVisible = false,
            projectionActive = true,
            displayId = 6,
            keyguardShowing = true,
            deviceLocked = true,
            interactive = true,
            settledUnlocked = false,
            desktopVisible = true,
            nativeNavBarVisible = false,
        ))
    }

    @Test fun nonDesktopAppWithVisibleNativeNavBarKeepsLockTaskbarWhileLocked() {
        assertTrue(DexLockTaskbarPolicy.nextVisible(
            currentlyVisible = false,
            projectionActive = true,
            displayId = 6,
            keyguardShowing = true,
            deviceLocked = true,
            interactive = true,
            settledUnlocked = false,
            desktopVisible = false,
            nativeNavBarVisible = true,
        ))
    }

    @Test fun singleNativeNavBarGlitchDoesNotConfirmVisibility() {
        val stability = DexLockTaskbarPolicy.NativeNavBarStability()
        assertFalse(stability.observe(true))
        assertFalse(stability.observe(false))
        assertFalse(stability.observe(true))
        assertFalse(stability.current)
    }

    @Test fun nativeNavBarNeedsConfirmSampleAndHidesImmediatelyOnDisappear() {
        val stability = DexLockTaskbarPolicy.NativeNavBarStability()
        assertFalse(stability.observe(true))
        assertFalse(stability.observe(true))
        assertTrue(stability.observe(true))
        assertTrue(stability.observe(true))
        assertFalse(stability.observe(false))
        assertFalse(stability.current)
    }

    @Test fun stabilityResetsOnDisplayChange() {
        val stability = DexLockTaskbarPolicy.NativeNavBarStability()
        assertFalse(stability.observe(true))
        assertFalse(stability.observe(true))
        assertTrue(stability.observe(true))
        stability.reset()
        assertFalse(stability.observe(true))
        assertFalse(stability.current)
    }
}
