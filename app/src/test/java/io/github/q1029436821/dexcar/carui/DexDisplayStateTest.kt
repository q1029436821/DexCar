package io.github.q1029436821.dexcar.carui

import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import io.github.q1029436821.dexcar.session.DexCarRepo

/**
 * 多任务中心（Task Switcher）开关记账的回归测试。
 *
 * 这套状态专门用来修“打开了收不回去”：窗口 dump 偶发滞后时 taskSwitcherVisible 会短暂为 false，
 * 宿主必须靠自己的开关记账（[DexDisplayState.recentsLikelyOpen]）保证紧接着的第二次点击是“收起”，
 * 而不是又开一次。
 */
class DexDisplayStateTest {

    @Before
    fun setUp() {
        DexDisplayState.logSink = {}
        DexDisplayState.markRecentsClosed()
        DexDisplayState.setOverlays(notificationShade = false, taskSwitcher = false)
        DexDisplayState.setDesktopVisible(false)
    }

    @After
    fun tearDown() {
        DexDisplayState.markRecentsClosed()
        DexDisplayState.setOverlays(notificationShade = false, taskSwitcher = false)
        DexDisplayState.logSink = { DexCarRepo.log(it) }
    }

    @Test
    fun `initial state has no recents toggle recorded`() {
        assertFalse(DexDisplayState.recentsLikelyOpen)
    }

    @Test
    fun `markRecentsOpen makes the toggle armed`() {
        DexDisplayState.markRecentsOpen()

        assertTrue(DexDisplayState.recentsLikelyOpen)
        assertTrue(DexDisplayState.recentsOpenedForMs >= 0L)
    }

    @Test
    fun `markRecentsClosed disarms the toggle`() {
        DexDisplayState.markRecentsOpen()

        DexDisplayState.markRecentsClosed()

        assertFalse(DexDisplayState.recentsLikelyOpen)
        assertTrue(DexDisplayState.recentsOpenedForMs < 0L)
    }

    /** 窗口 dump 报“多任务中心可见”时同样要记账（不是只有宿主主动打开才算）。 */
    @Test
    fun `visible task switcher arms the toggle`() {
        DexDisplayState.setOverlays(notificationShade = false, taskSwitcher = true)

        assertTrue(DexDisplayState.taskSwitcherVisible)
        assertTrue(DexDisplayState.recentsLikelyOpen)
    }

    /** 桌面真正回到前台 ⇒ 多任务中心必然已收起，记账要同步清掉，否则下一次点击会被误判成“收起”。 */
    @Test
    fun `desktop visible disarms the toggle and clears overlays`() {
        DexDisplayState.setOverlays(notificationShade = false, taskSwitcher = true)
        DexDisplayState.markRecentsOpen()

        DexDisplayState.setDesktopVisible(true)

        assertTrue(DexDisplayState.desktopVisible)
        assertFalse(DexDisplayState.taskSwitcherVisible)
        assertFalse(DexDisplayState.notificationShadeVisible)
        assertFalse(DexDisplayState.recentsLikelyOpen)
    }

    /** 隐藏桌面（应用在前）不能顺手把多任务中心记账清掉：那时多任务中心可能正开着。 */
    @Test
    fun `hiding desktop keeps the recents toggle armed`() {
        DexDisplayState.markRecentsOpen()

        DexDisplayState.setDesktopVisible(false)

        assertFalse(DexDisplayState.desktopVisible)
        assertTrue(DexDisplayState.recentsLikelyOpen)
    }

    @Test
    fun `shade overlay does not arm the recents toggle`() {
        DexDisplayState.setOverlays(notificationShade = true, taskSwitcher = false)

        assertTrue(DexDisplayState.notificationShadeVisible)
        assertFalse(DexDisplayState.recentsLikelyOpen)
    }

    /**
     * 停会话回归：只清 overlay 标志不会清掉开关记账。stopLocked 必须额外
     * markRecentsClosed + setDesktopVisible(true)，否则上一会话“多任务中心开着”
     * 的记录会在 60s 窗口内泄漏进下一会话，第一次点 Recents 被误判成“收起”。
     */
    @Test
    fun `clearing overlays alone keeps the toggle armed across sessions`() {
        DexDisplayState.markRecentsOpen()

        DexDisplayState.setOverlays(notificationShade = false, taskSwitcher = false)
        assertTrue(DexDisplayState.recentsLikelyOpen)

        // stopLocked 的完整收尾顺序。
        DexDisplayState.markRecentsClosed()
        DexDisplayState.setDesktopVisible(true)
        assertFalse(DexDisplayState.recentsLikelyOpen)
        assertTrue(DexDisplayState.desktopVisible)
    }
}