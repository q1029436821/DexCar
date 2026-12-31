package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.carui.DexDisplayState.WindowBounds
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DexWindowProfilePolicyTest {
    @Test
    fun wechat_defaultsToPortraitWindowAndClampsNormalWidth() {
        assertEquals(320, DexWindowProfilePolicy.minWidthPx(DexWindowProfilePolicy.WECHAT_PACKAGE, 1280))
        assertEquals(640, DexWindowProfilePolicy.maxNormalWidthPx(DexWindowProfilePolicy.WECHAT_PACKAGE, 1280))

        // 即使系统给出几乎铺满的任务边界，微信首次也直接给 480 宽的竖向窗口（居中）。
        val task = WindowBounds(29, 29, 1251, 635)
        val visual = DexWindowProfilePolicy.targetVisual(
            DexWindowProfilePolicy.WECHAT_PACKAGE, task, 1280, 720, 56, 40, null,
        )
        assertEquals(WindowBounds(400, 0, 880, 664), visual)
    }

    @Test
    fun wechat_keepsSavedPortraitSizeAndRejectsOutOfRangeSavedSizes() {
        val task = WindowBounds(29, 29, 1251, 635)
        val saved = WindowBounds(260, 40, 760, 640)
        val restored = DexWindowProfilePolicy.targetVisual(
            DexWindowProfilePolicy.WECHAT_PACKAGE, task, 1280, 720, 56, 40, saved,
        )
        assertEquals(saved, restored)

        // 存得太宽（1000px）会被压回微信常规最大宽度 640。
        val tooWideSaved = WindowBounds(100, 0, 1100, 664)
        val clampedWide = DexWindowProfilePolicy.targetVisual(
            DexWindowProfilePolicy.WECHAT_PACKAGE, task, 1280, 720, 56, 40, tooWideSaved,
        )
        assertEquals(640, DexWindowChromeLayout.width(clampedWide))

        // 存得太窄（300px）会被撑回全局最小宽度 320，而不是旧版微信专有的 422。
        val tooNarrowSaved = WindowBounds(0, 0, 300, 500)
        val clampedNarrow = DexWindowProfilePolicy.targetVisual(
            DexWindowProfilePolicy.WECHAT_PACKAGE, task, 1280, 720, 56, 40, tooNarrowSaved,
        )
        assertEquals(320, DexWindowChromeLayout.width(clampedNarrow))
        assertTrue(clampedNarrow.left >= 0 && clampedNarrow.right <= 1280)
    }

    @Test
    fun neteaseAndDouyin_allowPhonePortraitMinWidthAndOtherAppsUseGlobalDefault() {
        assertEquals(320, DexWindowProfilePolicy.minWidthPx(DexWindowProfilePolicy.NETEASE_PACKAGE, 1280))
        assertEquals(1280, DexWindowProfilePolicy.maxNormalWidthPx(DexWindowProfilePolicy.NETEASE_PACKAGE, 1280))
        assertEquals(320, DexWindowProfilePolicy.minWidthPx(DexWindowProfilePolicy.DOUYIN_PACKAGE, 1280))
        assertEquals(320, DexWindowProfilePolicy.minWidthPx("com.example.other", 1280))
        assertEquals(1280, DexWindowProfilePolicy.maxNormalWidthPx("com.example.other", 1280))

        // 网易云系统默认给 600 宽保持 600，不再被旧版 666 最小宽度撑大。
        val task = WindowBounds(40, 40, 640, 640)
        val visual = DexWindowProfilePolicy.targetVisual(
            DexWindowProfilePolicy.NETEASE_PACKAGE, task, 1280, 720, 56, 40, null,
        )
        assertEquals(600, DexWindowChromeLayout.width(visual))

        // 已保存的手机竖屏窗口（320×660，宽高比约 9:18.6）可以原样恢复，不会被最小宽度撑宽。
        val portrait = WindowBounds(40, 0, 360, 660)
        val restored = DexWindowProfilePolicy.targetVisual(
            DexWindowProfilePolicy.NETEASE_PACKAGE, task, 1280, 720, 56, 40, portrait,
        )
        assertEquals(portrait, restored)
    }

    @Test
    fun savedBounds_roundTripAndScaleWithScreenSize() {
        val visual = WindowBounds(260, 40, 760, 640)
        val raw = DexWindowProfilePolicy.encodeSaved(visual, 1280, 720)
        assertEquals(visual, DexWindowProfilePolicy.decodeSaved(raw, 1280, 720))

        // 副屏换成分辨率时按比例换算，不越出合法格式。
        val scaled = DexWindowProfilePolicy.decodeSaved(raw, 1920, 1080)
        assertEquals(WindowBounds(390, 60, 1140, 960), scaled)
        assertNull(DexWindowProfilePolicy.decodeSaved("bad", 1280, 720))
        assertNull(DexWindowProfilePolicy.decodeSaved("1280,720,300,40,200,640", 1280, 720))
    }

    @Test
    fun sanitizeForSave_enforcesProfileWidthScreenBounds() {
        val pkg = DexWindowProfilePolicy.WECHAT_PACKAGE
        val wide = DexWindowProfilePolicy.sanitizeForSave(pkg, WindowBounds(1000, 0, 1900, 600), 1280, 720)
        assertEquals(640, DexWindowChromeLayout.width(wide))
        assertTrue(wide.right <= 1280)
        val narrow = DexWindowProfilePolicy.sanitizeForSave(pkg, WindowBounds(0, 0, 100, 400), 1280, 720)
        assertEquals(320, DexWindowChromeLayout.width(narrow))
        val negative = DexWindowProfilePolicy.sanitizeForSave(pkg, WindowBounds(-200, -50, 500, 900), 1280, 720)
        assertEquals(0, negative.left)
        assertEquals(0, negative.top)
        assertTrue(negative.bottom <= 720)
        assertFalse(negative.right <= negative.left)
    }
}