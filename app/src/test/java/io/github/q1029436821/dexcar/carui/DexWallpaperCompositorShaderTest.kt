package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexWallpaperCompositorShaderTest {
    @Test fun freeformMasksKeepDesktopWidgetPixelsOutsideWindows() {
        val shader = DexWallpaperCompositor.DEX_FS
        // 窗口内保持不透明；窗口外仍按桌面模式把纯黑背景 key 透明，但保留小组件/图标等非黑像素。
        assertTrue(shader.contains("float a = max(desktopAlpha, inside);"))
        assertFalse(shader.contains("mix(desktopAlpha, inside, hasWindow)"))
    }
}
