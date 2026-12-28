package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.carui.DexDisplayState.WindowBounds
import io.github.q1029436821.dexcar.carui.DexWindowChromeLayout.Hit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexWindowChromeLayoutTest {
    @Test
    fun titleHeight_scalesWithScreenHeight() {
        assertEquals(40, DexWindowChromeLayout.titleHeight(720))
        assertEquals(60, DexWindowChromeLayout.titleHeight(1080))
        assertEquals(30, DexWindowChromeLayout.titleHeight(200))
    }

    @Test
    fun initialVisual_placesTitleBarAboveContentAndKeepsContentHeight() {
        val task = WindowBounds(480, 29, 1113, 635)
        val visual = DexWindowChromeLayout.initialVisual(task, 1280, 720, 56, 40)
        // 上方只有 29px，不够 40px 标题栏：整体下移 11px 并把底部向下补 11px，应用高度保持 606px。
        assertEquals(WindowBounds(480, 0, 1113, 646), visual)
        val content = DexWindowChromeLayout.contentFromVisual(visual, 40)
        assertEquals(WindowBounds(480, 40, 1113, 646), content)
        assertEquals(606, content.bottom - content.top)
        assertTrue(content.bottom <= 720 - 56)

        // DeX 重开同一应用会沿用上一次的 content bounds：再装饰一次必须得到同一个 visual，不能每开一次掉一截高度。
        val again = DexWindowChromeLayout.initialVisual(content, 1280, 720, 56, 40)
        assertEquals(visual, again)
    }

    @Test
    fun initialVisual_clampsWindowThatOverlapsTaskbarOrLeavesScreen() {
        val task = WindowBounds(-100, 0, 1400, 900)
        val visual = DexWindowChromeLayout.initialVisual(task, 1280, 720, 56, 40)
        assertEquals(WindowBounds(0, 0, 1280, 664), visual)
        val content = DexWindowChromeLayout.contentFromVisual(visual, 40)
        assertEquals(WindowBounds(0, 40, 1280, 664), content)
        // 内容已经贴着任务栏上沿，重开时保持稳定。
        assertEquals(visual, DexWindowChromeLayout.initialVisual(content, 1280, 720, 56, 40))
    }

    @Test
    fun initialVisual_keepsWindowWithRoomAboveStable() {
        val task = WindowBounds(112, 98, 1280, 664)
        val visual = DexWindowChromeLayout.initialVisual(task, 1280, 720, 56, 40)
        assertEquals(WindowBounds(112, 58, 1280, 664), visual)
        assertEquals(task, DexWindowChromeLayout.contentFromVisual(visual, 40))
    }

    @Test
    fun hit_isDragInsideTitleAndMaxButtonOnRight() {
        val visual = WindowBounds(100, 80, 900, 560)
        val titleH = 40
        assertEquals(Hit.DRAG, DexWindowChromeLayout.hit(visual, titleH, 300, 90, false))
        assertEquals(Hit.DRAG, DexWindowChromeLayout.hit(visual, titleH, 120, 100, true))
        assertEquals(Hit.NONE, DexWindowChromeLayout.hit(visual, titleH, 300, 130, false))
        assertEquals(Hit.NONE, DexWindowChromeLayout.hit(visual, titleH, 50, 90, false))

        val button = DexWindowChromeLayout.maxButtonBounds(visual, titleH)
        val bx = (button.left + button.right) / 2
        val by = (button.top + button.bottom) / 2
        assertEquals(Hit.MAXIMIZE, DexWindowChromeLayout.hit(visual, titleH, bx, by, false))
        assertEquals(Hit.RESTORE, DexWindowChromeLayout.hit(visual, titleH, bx, by, true))
    }

    @Test
    fun maxVisual_fillsScreenAboveLockTaskbar() {
        val max = DexWindowChromeLayout.maxVisual(1280, 720, 56)
        assertEquals(WindowBounds(0, 0, 1280, 664), max)
        assertEquals(WindowBounds(0, 40, 1280, 664), DexWindowChromeLayout.contentFromVisual(max, 40))
        // 最大化后按钮仍可点，能点回还原。
        val button = DexWindowChromeLayout.maxButtonBounds(max, 40)
        assertEquals(Hit.RESTORE, DexWindowChromeLayout.hit(max, 40, button.right - 2, button.top + 2, true))
    }

    @Test
    fun moveVisual_clampsInsideUsableArea() {
        val start = WindowBounds(100, 100, 700, 500)
        val moved = DexWindowChromeLayout.moveVisual(start, 5000, 5000, 1280, 720, 56, 40)
        assertEquals(WindowBounds(680, 264, 1280, 664), moved)
        val back = DexWindowChromeLayout.moveVisual(start, -5000, -5000, 1280, 720, 56, 40)
        assertEquals(WindowBounds(0, 0, 600, 400), back)
    }

    @Test
    fun restoreVisual_usesSavedOrFallbackAndClamps() {
        val saved = WindowBounds(480, 29, 1113, 635)
        assertEquals(saved, DexWindowChromeLayout.restoreVisual(saved, 1280, 720, 56, 40))
        val fallback = DexWindowChromeLayout.restoreVisual(null, 1280, 720, 56, 40)
        assertEquals(WindowBounds(40, 40, 1240, 664), fallback)
        val bad = DexWindowChromeLayout.restoreVisual(WindowBounds(1200, 900, 1400, 1400), 1280, 720, 56, 40)
        assertEquals(WindowBounds(960, 164, 1280, 664), bad)
        assertTrue(bad.left >= 0 && bad.top >= 0 && bad.right <= 1280 && bad.bottom <= 664)
    }

    @Test
    fun resizeHit_detectsEdgesAndCornersInsideWindowOnly() {
        val visual = WindowBounds(100, 100, 700, 500)
        assertEquals(Hit.RESIZE_RIGHT, DexWindowChromeLayout.resizeHit(visual, 40, 695, 300, false))
        assertEquals(Hit.RESIZE_LEFT, DexWindowChromeLayout.resizeHit(visual, 40, 102, 300, false))
        assertEquals(Hit.RESIZE_BOTTOM, DexWindowChromeLayout.resizeHit(visual, 40, 400, 497, false))
        assertEquals(Hit.RESIZE_TOP, DexWindowChromeLayout.resizeHit(visual, 40, 400, 102, false))
        assertEquals(Hit.RESIZE_BOTTOM_RIGHT, DexWindowChromeLayout.resizeHit(visual, 40, 698, 498, false))
        assertEquals(Hit.RESIZE_TOP_LEFT, DexWindowChromeLayout.resizeHit(visual, 40, 102, 102, false))
        assertEquals(Hit.RESIZE_TOP_RIGHT, DexWindowChromeLayout.resizeHit(visual, 40, 698, 102, false))
        assertEquals(Hit.RESIZE_BOTTOM_LEFT, DexWindowChromeLayout.resizeHit(visual, 40, 102, 498, false))
        assertEquals(Hit.NONE, DexWindowChromeLayout.resizeHit(visual, 40, 400, 300, false))
        assertEquals(Hit.NONE, DexWindowChromeLayout.resizeHit(visual, 40, 698, 498, true))
        assertEquals(Hit.NONE, DexWindowChromeLayout.resizeHit(visual, 40, 99, 300, false))
    }

    @Test
    fun resizeVisual_adjustsOnlyDraggedEdgesWithMinAndScreenClamps() {
        val start = WindowBounds(100, 80, 900, 560)
        // 拖右边：只改 right，且不能超过屏幕宽度。
        val right = DexWindowChromeLayout.resizeVisual(start, Hit.RESIZE_RIGHT, 500, 0, 1280, 720, 56, 40)
        assertEquals(WindowBounds(100, 80, 1280, 560), right)
        // 拖右边往左缩到最小宽度 320。
        val shrink = DexWindowChromeLayout.resizeVisual(start, Hit.RESIZE_RIGHT, -2000, 0, 1280, 720, 56, 40)
        assertEquals(WindowBounds(100, 80, 420, 560), shrink)
        // 拖左边：右边固定，左边不小于 0。
        val left = DexWindowChromeLayout.resizeVisual(start, Hit.RESIZE_LEFT, -300, 0, 1280, 720, 56, 40)
        assertEquals(WindowBounds(0, 80, 900, 560), left)
        // 拖下边：只改 bottom，不超过任务栏上沿 664。
        val bottom = DexWindowChromeLayout.resizeVisual(start, Hit.RESIZE_BOTTOM, 0, 500, 1280, 720, 56, 40)
        assertEquals(WindowBounds(100, 80, 900, 664), bottom)
        // 拖上边：底边固定，标题栏+内容不压到 160px 内容最小高度。
        val top = DexWindowChromeLayout.resizeVisual(start, Hit.RESIZE_TOP, 0, 900, 1280, 720, 56, 40)
        assertEquals(WindowBounds(100, 560 - (40 + 160), 900, 560), top)
        // 拖右下角：宽高同时变。
        val corner = DexWindowChromeLayout.resizeVisual(start, Hit.RESIZE_BOTTOM_RIGHT, -200, 80, 1280, 720, 56, 40)
        assertEquals(WindowBounds(100, 80, 700, 640), corner)
    }

    @Test
    fun titleBar_hasCloseMinimizeAndMaxButtonsInOrder() {
        val visual = WindowBounds(100, 80, 900, 560)
        val titleH = 40
        val max = DexWindowChromeLayout.maxButtonBounds(visual, titleH)
        val min = DexWindowChromeLayout.minButtonBounds(visual, titleH)
        val close = DexWindowChromeLayout.closeButtonBounds(visual, titleH)
        assertTrue(max.right <= min.left)
        assertTrue(min.right <= close.left)
        assertTrue(close.right <= visual.right - 6)
        assertEquals(Hit.MAXIMIZE, DexWindowChromeLayout.hit(visual, titleH, (max.left + max.right) / 2, (max.top + max.bottom) / 2, false))
        assertEquals(Hit.MINIMIZE, DexWindowChromeLayout.hit(visual, titleH, (min.left + min.right) / 2, (min.top + min.bottom) / 2, false))
        assertEquals(Hit.CLOSE, DexWindowChromeLayout.hit(visual, titleH, (close.left + close.right) / 2, (close.top + close.bottom) / 2, false))
        // 最大化只切换胶囊按钮的命中，最小化/关闭仍可用。
        assertEquals(Hit.RESTORE, DexWindowChromeLayout.hit(visual, titleH, (max.left + max.right) / 2, (max.top + max.bottom) / 2, true))
        assertEquals(Hit.MINIMIZE, DexWindowChromeLayout.hit(visual, titleH, (min.left + min.right) / 2, (min.top + min.bottom) / 2, true))
        assertEquals(Hit.CLOSE, DexWindowChromeLayout.hit(visual, titleH, (close.left + close.right) / 2, (close.top + close.bottom) / 2, true))
    }

    @Test
    fun resizeAndClamp_respectPerAppMinAndMaxWidth() {
        val start = WindowBounds(100, 80, 900, 560)
        // 微信类应用：常规窗口限制在 422~640。
        val shrinkRight = DexWindowChromeLayout.resizeVisual(
            start, Hit.RESIZE_RIGHT, -2000, 0, 1280, 720, 56, 40, minWidth = 422, maxWidth = 640,
        )
        assertEquals(WindowBounds(100, 80, 522, 560), shrinkRight)
        val growRight = DexWindowChromeLayout.resizeVisual(
            start, Hit.RESIZE_RIGHT, 2000, 0, 1280, 720, 56, 40, minWidth = 422, maxWidth = 640,
        )
        assertEquals(WindowBounds(100, 80, 740, 560), growRight)
        // 拖左边：右边固定，宽度最多 640 → left 最小 260。
        val growLeft = DexWindowChromeLayout.resizeVisual(
            start, Hit.RESIZE_LEFT, -2000, 0, 1280, 720, 56, 40, minWidth = 422, maxWidth = 640,
        )
        assertEquals(WindowBounds(260, 80, 900, 560), growLeft)
        // clampVisual 同样遵守上下限，并保持窗口在屏幕内。
        val tooWide = DexWindowChromeLayout.clampVisual(
            WindowBounds(300, 0, 1100, 664), 1280, 720, 56, 40, minWidth = 422, maxWidth = 640,
        )
        assertEquals(640, DexWindowChromeLayout.width(tooWide))
        assertEquals(WindowBounds(300, 0, 940, 664), tooWide)
        val tooNarrow = DexWindowChromeLayout.clampVisual(
            WindowBounds(0, 0, 300, 500), 1280, 720, 56, 40, minWidth = 422, maxWidth = 640,
        )
        assertEquals(WindowBounds(0, 0, 422, 500), tooNarrow)
    }

    @Test
    fun sameBounds_toleratesSmallSystemRounding() {
        val a = WindowBounds(480, 69, 1113, 635)
        assertTrue(DexWindowChromeLayout.sameBounds(a, WindowBounds(482, 71, 1111, 633)))
        assertFalse(DexWindowChromeLayout.sameBounds(a, WindowBounds(480, 29, 1113, 635)))
    }
}