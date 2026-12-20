package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DexAutoMapTest {
    @Test
    fun `amap and baidu selections map to their packages`() {
        assertEquals(DexAutoMap.PACKAGE_AMAP, DexAutoMap.packageFor("amap"))
        assertEquals(DexAutoMap.PACKAGE_BAIDU, DexAutoMap.packageFor("baidu"))
        assertEquals("com.autonavi.minimap", DexAutoMap.PACKAGE_AMAP)
        assertEquals("com.baidu.BaiduMap", DexAutoMap.PACKAGE_BAIDU)
        assertNull(DexAutoMap.packageFor("off"))
        assertNull(DexAutoMap.packageFor("unknown"))
        assertEquals(DexAutoMap.APP_OFF, DexAutoMap.normalizeApp(null))
        assertEquals(DexAutoMap.APP_OFF, DexAutoMap.normalizeApp("weird"))
        assertEquals(DexAutoMap.APP_AMAP, DexAutoMap.normalizeApp("amap"))
        assertEquals(DexAutoMap.APP_BAIDU, DexAutoMap.normalizeApp("baidu"))
        assertEquals("高德地图", DexAutoMap.labelFor("amap"))
        assertEquals("百度地图", DexAutoMap.labelFor("baidu"))
    }

    @Test
    fun `explicit component launches fullscreen on target display`() {
        val cmd = DexAutoMap.launchCommand(
            7,
            DexAutoMap.PACKAGE_BAIDU,
            "com.baidu.BaiduMap/com.baidu.baidumaps.WelcomeScreen.Alias0",
        )
        assertTrue(cmd.contains("--display 7"))
        assertTrue(cmd.contains("--windowingMode 1"))
        assertTrue(cmd.contains("-n 'com.baidu.BaiduMap/com.baidu.baidumaps.WelcomeScreen.Alias0'"))
        // 不再使用 freeform，也不带任何固定位置/大小参数。
        assertFalse(cmd.contains("--windowingMode 5"))
        assertFalse(cmd.contains("resize"))
        assertFalse(cmd.contains("bounds"))
    }

    @Test
    fun `implicit launch also stays fullscreen without pinning coordinates`() {
        val cmd = DexAutoMap.launchCommand(12, DexAutoMap.PACKAGE_AMAP, null)
        assertTrue(cmd.contains("--display 12"))
        assertTrue(cmd.contains("--windowingMode 1"))
        assertTrue(cmd.contains("-p com.autonavi.minimap"))
        assertFalse(cmd.contains("--windowingMode 5"))
        assertFalse(cmd.contains("WINDOWING_MODE_FREEFORM"))
    }
}