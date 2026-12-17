package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Test

class DexDisplayDensityTest {
    @Test
    fun `720p keeps 600dp above the 56px taskbar`() {
        // 720p 全屏应用可用高度 720-56=664px；170dpi 下为 625dp，仍命中 sw600dp 平板布局。
        assertEquals(170, DexDisplayDensity.forDisplay(1280, 720))
        assertEquals(170, DexDisplayDensity.forDisplay(1920, 720))
    }

    @Test
    fun `higher resolutions scale proportionally`() {
        assertEquals(270, DexDisplayDensity.forDisplay(1920, 1080))
        assertEquals(360, DexDisplayDensity.forDisplay(2560, 1440))
        assertEquals(480, DexDisplayDensity.forDisplay(3840, 2160))
    }

    @Test
    fun `every common resolution keeps at least 600dp above taskbar`() {
        listOf(1280 to 720, 1920 to 720, 1920 to 1080, 2560 to 1440, 3840 to 2160).forEach { (w, h) ->
            val dpi = DexDisplayDensity.forDisplay(w, h)
            val shortestDp = minOf(w, h) * 160f / dpi
            assertEquals(true, shortestDp >= 600f)
            val contentDp = (minOf(w, h) - 56) * 160f / dpi
            assertEquals("$w x $h @ ${dpi}dpi contentDp=$contentDp", true, contentDp >= 600f)
        }
    }
}
