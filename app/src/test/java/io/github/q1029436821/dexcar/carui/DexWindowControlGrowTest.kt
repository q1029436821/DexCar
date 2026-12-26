package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** freeform 收敛判定：新开窗不再启动后二次 resize；只收敛用户主动最大化的窗口。 */
class DexWindowControlGrowTest {
    @Test
    fun newFreeformWindowKeepsSystemBounds() {
        // 车机日志里百度地图/微信/抖音新开窗默认 957x635、1197x635：绝不二次 am task resize。
        assertFalse(DexWindowControl.shouldConvergeMaximizedTask(bottom = 635, screenH = 720))
        assertFalse(DexWindowControl.shouldConvergeMaximizedTask(bottom = 606, screenH = 720))
        assertFalse(DexWindowControl.shouldConvergeMaximizedTask(bottom = 664, screenH = 720))
        assertFalse(DexWindowControl.shouldConvergeMaximizedTask(bottom = 500, screenH = 720))
    }

    @Test
    fun portraitFreeformWindowAlsoKeepsSystemBounds() {
        assertFalse(DexWindowControl.shouldConvergeMaximizedTask(bottom = 600, screenH = 720))
        assertFalse(DexWindowControl.shouldConvergeMaximizedTask(bottom = 712, screenH = 720))
    }

    @Test
    fun maximizedWindowConvergesAboveTaskbar() {
        // 用户手动最大化（bottom 接近整屏高）：只收敛一次到 664（720 - 56 任务栏）之上。
        assertTrue(DexWindowControl.shouldConvergeMaximizedTask(bottom = 714, screenH = 720))
        assertTrue(DexWindowControl.shouldConvergeMaximizedTask(bottom = 718, screenH = 720))
        assertTrue(DexWindowControl.shouldConvergeMaximizedTask(bottom = 720, screenH = 720))
    }
}