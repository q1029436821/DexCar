package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DexLockAppDrawerLayoutTest {
    @Test fun metricsFitTaskbarAboveContentFor720p() {
        val m = DexLockAppDrawerLayout.metrics(1280, 720 - 56)
        assertEquals(9, m.columns)
        assertEquals(5, m.rows)
        assertEquals(45, m.pageSize)
        assertEquals(664, m.height)
        assertTrue(m.iconSize >= 48f)
        assertTrue(m.cellWidth > m.iconSize)
        assertTrue(m.gridTop + m.cellHeight * m.rows <= m.height - m.footerHeight + 0.5f)
    }

    @Test fun firstCellTapHitsFirstAppAndEmptyAreasMiss() {
        val m = DexLockAppDrawerLayout.metrics(1280, 664)
        val firstX = (m.marginX + m.cellWidth / 2f).toInt()
        val firstY = (m.gridTop + m.cellHeight / 2f).toInt()
        assertEquals(
            DexLockAppDrawerLayout.Hit.App(0),
            DexLockAppDrawerLayout.hit(m, pageCount = 3, itemCountOnPage = 45, x = firstX, y = firstY),
        )
        assertEquals(
            DexLockAppDrawerLayout.Hit.None,
            DexLockAppDrawerLayout.hit(m, pageCount = 3, itemCountOnPage = 2, x = firstX + m.cellWidth.toInt() * 2, y = firstY),
        )
        assertEquals(
            DexLockAppDrawerLayout.Hit.None,
            DexLockAppDrawerLayout.hit(m, pageCount = 3, itemCountOnPage = 45, x = 2, y = firstY),
        )
    }

    @Test fun closeAndPagingButtonsUseSameBoxesForDrawAndHit() {
        val m = DexLockAppDrawerLayout.metrics(1280, 664)
        val close = DexLockAppDrawerLayout.closeBox(m)
        assertEquals(
            DexLockAppDrawerLayout.Hit.Close,
            DexLockAppDrawerLayout.hit(
                m, 3, 45,
                ((close.left + close.right) / 2).toInt(),
                ((close.top + close.bottom) / 2).toInt(),
            ),
        )
        val prev = DexLockAppDrawerLayout.prevBox(m)
        val next = DexLockAppDrawerLayout.nextBox(m)
        assertTrue(prev.right < next.left)
        assertEquals(
            DexLockAppDrawerLayout.Hit.Prev,
            DexLockAppDrawerLayout.hit(
                m, 3, 45,
                ((prev.left + prev.right) / 2).toInt(),
                ((prev.top + prev.bottom) / 2).toInt(),
            ),
        )
        assertEquals(
            DexLockAppDrawerLayout.Hit.Next,
            DexLockAppDrawerLayout.hit(
                m, 3, 45,
                ((next.left + next.right) / 2).toInt(),
                ((next.top + next.bottom) / 2).toInt(),
            ),
        )
        // 只有一页时，翻页区域不响应，避免误触翻页。
        assertEquals(
            DexLockAppDrawerLayout.Hit.None,
            DexLockAppDrawerLayout.hit(
                m, 1, 10,
                ((prev.left + prev.right) / 2).toInt(),
                ((prev.top + prev.bottom) / 2).toInt(),
            ),
        )
    }

    @Test fun pagesCoverEveryAppExactlyOnce() {
        assertEquals(1, DexLockAppDrawerLayout.pageCount(0, 45))
        assertEquals(3, DexLockAppDrawerLayout.pageCount(100, 45))
        assertEquals(0, DexLockAppDrawerLayout.pageItemsStart(0, 45, 100))
        assertEquals(45, DexLockAppDrawerLayout.pageItemsCount(0, 45, 100))
        assertEquals(90, DexLockAppDrawerLayout.pageItemsStart(2, 45, 100))
        assertEquals(10, DexLockAppDrawerLayout.pageItemsCount(2, 45, 100))
        assertEquals(2, DexLockAppDrawerLayout.clampPage(5, 3))
        assertEquals(0, DexLockAppDrawerLayout.clampPage(-1, 3))
    }

    @Test fun narrowAndShortContentStillProducesClickableGrid() {
        val m = DexLockAppDrawerLayout.metrics(720, 400)
        assertTrue(m.columns >= 5)
        assertTrue(m.rows >= 1)
        assertTrue(m.pageSize >= 5)
        assertEquals(0, m.gridTop.toInt() - m.headerHeight)
    }
}