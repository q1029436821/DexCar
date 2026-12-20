package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexAutoMapTest {
    @Test
    fun `1280x720 with 56 taskbar pins map to right two thirds`() {
        val b = DexAutoMap.targetBounds(1280, 720, 56)
        assertEquals(416, b.left)
        assertEquals(0, b.top)
        assertEquals(1280, b.right)
        assertEquals(664, b.bottom)
        // 右侧宽度约 2/3，左侧仍保留约 1/3 桌面
        val mapWidth = b.right - b.left
        assertTrue(mapWidth in 840..890)
    }

    @Test
    fun `tiny or unusual screen sizes remain valid bounds`() {
        val b = DexAutoMap.targetBounds(320, 240, 999)
        assertTrue(b.left >= 0)
        assertTrue(b.left < b.right)
        assertTrue(b.bottom >= 120)
        assertTrue(b.bottom <= 240)
    }

    @Test
    fun `matches tolerates a few pixels of system rounding`() {
        val target = DexAutoMap.targetBounds(1280, 720, 56)
        val exact = DexWindowControl.DeckTask(
            7, DexAutoMap.PACKAGE, 1280, 664, mode = "freeform", left = 416, top = 0,
        )
        val near = exact.copy(left = 420, top = 2, right = 1275, bottom = 660)
        val wrong = exact.copy(left = 200, right = 900, bottom = 500)
        // 满宽铺满（left=0）时 right/bottom 相同，但左边缘不对，不能误判为已固定到右侧
        val fullWidth = exact.copy(left = 0)
        assertTrue(DexAutoMap.matches(exact, target))
        assertTrue(DexAutoMap.matches(near, target))
        assertFalse(DexAutoMap.matches(wrong, target))
        assertFalse(DexAutoMap.matches(fullWidth, target))
    }

    @Test
    fun `fullscreen task is left alone while freeform can be resized`() {
        assertFalse(DexAutoMap.isResizableMode("fullscreen"))
        assertTrue(DexAutoMap.isResizableMode("freeform"))
        assertTrue(DexAutoMap.isResizableMode("multi-window"))
    }
}