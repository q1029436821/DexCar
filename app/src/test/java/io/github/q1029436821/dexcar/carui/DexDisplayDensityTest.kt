package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Test

class DexDisplayDensityTest {
    @Test
    fun `720p uses standard tablet density`() {
        assertEquals(160, DexDisplayDensity.forDisplay(1280, 720))
        assertEquals(160, DexDisplayDensity.forDisplay(1920, 720))
    }

    @Test
    fun `higher resolutions scale proportionally`() {
        assertEquals(240, DexDisplayDensity.forDisplay(1920, 1080))
        assertEquals(320, DexDisplayDensity.forDisplay(2560, 1440))
        assertEquals(480, DexDisplayDensity.forDisplay(3840, 2160))
    }

    @Test
    fun `every common resolution keeps at least 600dp shortest side`() {
        listOf(1280 to 720, 1920 to 1080, 2560 to 1440, 3840 to 2160).forEach { (w, h) ->
            val dpi = DexDisplayDensity.forDisplay(w, h)
            val shortestDp = minOf(w, h) * 160f / dpi
            assertEquals(true, shortestDp >= 600f)
        }
    }
}
