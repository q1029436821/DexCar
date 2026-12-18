package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 自动铺满判定：竖屏自然边界的应用（抖音等）不能被拉成满屏宽中央竖条。 */
class DexWindowControlGrowTest {
    @Test
    fun landscapeNewWindowGrowsWhenAllowed() {
        // 微信默认横窗 1136x606，屏高 720：允许铺满。
        assertTrue(DexWindowControl.shouldGrowTask(right = 1136, bottom = 606, screenH = 720, allowGrow = true))
    }

    @Test
    fun portraitNewWindowNeverAutoGrows() {
        // 抖音默认竖窗 470x600：即使 allowGrow 也保留竖窗，不铺满。
        assertFalse(DexWindowControl.shouldGrowTask(right = 470, bottom = 600, screenH = 720, allowGrow = true))
        assertFalse(DexWindowControl.shouldGrowTask(right = 374, bottom = 664, screenH = 720, allowGrow = true))
    }

    @Test
    fun portraitNewWindowGrowsWhenOrientationOverrideEnabled() {
        // 微信/抖音在会话中启用了 OVERRIDE_ANY_ORIENTATION 组合：全宽后按横屏平板布局重排，
        // 1280 宽的平板微信/抖音均为完整横屏界面，因此竖屏自然边界也允许铺满。
        assertTrue(
            DexWindowControl.shouldGrowTask(
                right = 470, bottom = 600, screenH = 720, allowGrow = true, orientationOverride = true,
            ),
        )
        assertFalse(
            DexWindowControl.shouldGrowTask(
                right = 470, bottom = 600, screenH = 720, allowGrow = false, orientationOverride = true,
            ),
        )
    }

    @Test
    fun maximizedWindowAlwaysConverges() {
        // 用户手动最大化（bottom 接近整屏高）：无论横竖都收敛到任务栏之上。
        assertTrue(DexWindowControl.shouldGrowTask(right = 470, bottom = 718, screenH = 720, allowGrow = false))
        assertTrue(DexWindowControl.shouldGrowTask(right = 1280, bottom = 720, screenH = 720, allowGrow = false))
    }

    @Test
    fun restoreWithoutAllowGrowStays() {
        // 用户还原后的小横窗（allowGrow=false）不再干预。
        assertFalse(DexWindowControl.shouldGrowTask(right = 800, bottom = 500, screenH = 720, allowGrow = false))
    }
}