package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexAutoMapTest {
    @Test
    fun `1280x720 map width follows usable height`() {
        val b = DexAutoMap.targetBounds(1280, 720, 56, DexAutoMap.SIDE_RIGHT)
        // 可用高度 720-56=664，窗口宽度同样为 664，贴右满高
        assertEquals(664, b.right - b.left)
        assertEquals(664, b.bottom)
        assertEquals(616, b.left)
        assertEquals(0, b.top)
        assertEquals(1280, b.right)
    }

    @Test
    fun `ultrawide and left side adapt to screen`() {
        val wide = DexAutoMap.targetBounds(1920, 720, 56, DexAutoMap.SIDE_RIGHT)
        assertEquals(1920 - 664, wide.left)
        assertEquals(1920, wide.right)
        assertEquals(664, wide.bottom)

        val left = DexAutoMap.targetBounds(1280, 720, 56, DexAutoMap.SIDE_LEFT)
        assertEquals(0, left.left)
        assertEquals(664, left.right)
        assertEquals(664, left.bottom)
    }

    @Test
    fun `portrait screen uses full width and available height`() {
        val b = DexAutoMap.targetBounds(720, 1280, 80, DexAutoMap.SIDE_RIGHT)
        assertEquals(0, b.left)
        assertEquals(720, b.right)
        assertEquals(1200, b.bottom)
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
            7, DexAutoMap.PACKAGE_BAIDU, 1280, 664, mode = "freeform", left = 616, top = 0,
        )
        val near = exact.copy(left = 620, top = 2, right = 1275, bottom = 660)
        val wrong = exact.copy(left = 200, right = 900, bottom = 500)
        // 满宽铺满（left=0）不能误判为已固定到右侧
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

    @Test
    fun `unknown side falls back to right`() {
        assertEquals(DexAutoMap.SIDE_RIGHT, DexAutoMap.normalizeSide(null))
        assertEquals(DexAutoMap.SIDE_RIGHT, DexAutoMap.normalizeSide("weird"))
        assertEquals(DexAutoMap.SIDE_LEFT, DexAutoMap.normalizeSide(DexAutoMap.SIDE_LEFT))
    }

    @Test
    fun `amap and baidu selections map to their packages`() {
        assertEquals(DexAutoMap.PACKAGE_AMAP, DexAutoMap.packageFor("amap"))
        assertEquals(DexAutoMap.PACKAGE_BAIDU, DexAutoMap.packageFor("baidu"))
        assertEquals("com.autonavi.minimap", DexAutoMap.PACKAGE_AMAP)
        assertEquals(null, DexAutoMap.packageFor("off"))
        assertEquals(null, DexAutoMap.packageFor("unknown"))
        assertEquals(DexAutoMap.APP_OFF, DexAutoMap.normalizeApp(null))
        assertEquals(DexAutoMap.APP_OFF, DexAutoMap.normalizeApp("weird"))
        assertEquals(DexAutoMap.APP_AMAP, DexAutoMap.normalizeApp("amap"))
        assertEquals("高德地图", DexAutoMap.labelFor("amap"))
        assertEquals("百度地图", DexAutoMap.labelFor("baidu"))
    }
}
