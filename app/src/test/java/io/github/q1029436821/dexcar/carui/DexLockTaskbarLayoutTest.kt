package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DexLockTaskbarLayoutTest {
    @Test fun navAndIconAreasNeverOverlap() {
        assertEquals(182, DexLockTaskbarLayout.NAV_END_X)
        assertTrue(DexLockTaskbarLayout.ICON_START_X > DexLockTaskbarLayout.NAV_END_X)
        assertNull(DexLockTaskbarLayout.itemIndexAt(181, 1280, 56, 3))
        assertEquals(0, DexLockTaskbarLayout.itemIndexAt(DexLockTaskbarLayout.ICON_START_X, 1280, 56, 3))
    }

    @Test fun firstIconCellCenterMapsToIconIndex() {
        val m = DexLockTaskbarLayout.metrics(56)
        val left = DexLockTaskbarLayout.itemLeft(0, 56)
        assertEquals(0, DexLockTaskbarLayout.itemIndexAt(left + m.cellWidth / 2, 1280, 56, 3))
        assertEquals(1, DexLockTaskbarLayout.itemIndexAt(left + m.cellWidth + m.cellWidth / 2, 1280, 56, 3))
    }

    @Test fun onlyVisibleItemsAreClickable() {
        val capacity = DexLockTaskbarLayout.capacity(1280, 56)
        assertTrue(capacity > 0)
        val lastVisibleLeft = DexLockTaskbarLayout.itemLeft(capacity - 1, 56)
        assertEquals(capacity - 1, DexLockTaskbarLayout.itemIndexAt(lastVisibleLeft + 4, 1280, 56, 10))

        // itemCount 小于容量时，超出实际条目数的位置不能命中。
        assertNull(DexLockTaskbarLayout.itemIndexAt(DexLockTaskbarLayout.itemLeft(2, 56) + 4, 1280, 56, 2))
    }

    @Test fun capacityStaysWithinBoundsAcrossSupportedResolutions() {
        for ((width, height) in listOf(1280 to 56, 1920 to 56, 2560 to 56, 1280 to 94, 1920 to 94)) {
            val capacity = DexLockTaskbarLayout.capacity(width, height)
            assertTrue("width=$width height=$height cap=$capacity", capacity in 1..DexLockTaskbarLayout.MAX_VISIBLE_ICONS)
        }
        assertEquals(0, DexLockTaskbarLayout.capacity(150, 56))
        assertNull(DexLockTaskbarLayout.itemIndexAt(140, 150, 56, 3))
    }

    @Test fun rightReserveKeepsIconsOutOfClockArea() {
        val m = DexLockTaskbarLayout.metrics(56)
        val width = 1280
        val capacity = DexLockTaskbarLayout.capacity(width, 56)
        val lastRight = DexLockTaskbarLayout.itemLeft(capacity, 56)
        assertTrue(lastRight <= width - DexLockTaskbarLayout.rightReserve(width, 56))
        assertTrue(m.cellWidth > m.iconSize)
    }

    @Test fun lockTaskbarAlwaysOwnsWholeBottomStrip() {
        // 锁屏补位栏激活时，即使通知面板状态残留或非原生覆盖层，右侧图标区也必须由宿主接管。
        assertTrue(
            shouldRouteBottomBar(
                inBarY = true,
                lockTaskbarActive = true,
                dexOverlayNative = false,
                shadeVisible = true,
                navColumn = false,
            ),
        )
        assertFalse(
            shouldRouteBottomBar(
                inBarY = false,
                lockTaskbarActive = true,
                dexOverlayNative = true,
                shadeVisible = false,
                navColumn = true,
            ),
        )
        // 未锁屏、无补位栏时保留原规则：通知面板打开只接管左下三键，其余留给面板。
        assertFalse(
            shouldRouteBottomBar(
                inBarY = true,
                lockTaskbarActive = false,
                dexOverlayNative = false,
                shadeVisible = true,
                navColumn = false,
            ),
        )
        assertTrue(
            shouldRouteBottomBar(
                inBarY = true,
                lockTaskbarActive = false,
                dexOverlayNative = false,
                shadeVisible = true,
                navColumn = true,
            ),
        )
        // 原生覆盖层下也一样：面板打开时右侧媒体区不能被任务栏截走，否则暂停会被当鼠标点成下一首。
        assertFalse(
            shouldRouteBottomBar(
                inBarY = true,
                lockTaskbarActive = false,
                dexOverlayNative = true,
                shadeVisible = true,
                navColumn = false,
            ),
        )
        assertTrue(
            shouldRouteBottomBar(
                inBarY = true,
                lockTaskbarActive = false,
                dexOverlayNative = true,
                shadeVisible = false,
                navColumn = false,
            ),
        )
    }
}