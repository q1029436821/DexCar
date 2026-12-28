package io.github.q1029436821.dexcar.carui

import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 锁屏任务栏“所有应用”抽屉的像素布局（纯逻辑，可直接 JVM 单测）。
 *
 * 抽屉只占任务栏上方内容区（高度 = 屏幕高 - 任务栏高），底部任务栏保持可见可点；
 * 绘制与触摸命中共用同一份 [Metrics]，保证车机上看到的图标网格和点到的格子完全一致。
 */
internal object DexLockAppDrawerLayout {
    data class Metrics(
        val width: Int,
        val height: Int,
        val columns: Int,
        val rows: Int,
        val pageSize: Int,
        val marginX: Int,
        val headerHeight: Int,
        val footerHeight: Int,
        val iconSize: Float,
        val labelTextSize: Float,
        val cellWidth: Float,
        val cellHeight: Float,
        val gridTop: Float,
    )

    data class Box(val left: Float, val top: Float, val right: Float, val bottom: Float) {
        fun contains(x: Int, y: Int): Boolean =
            x >= left && x < right && y >= top && y < bottom
    }

    sealed interface Hit {
        data class App(val index: Int) : Hit
        data object Close : Hit
        data object Prev : Hit
        data object Next : Hit
        data object None : Hit
    }

    fun metrics(width: Int, height: Int): Metrics {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val header = (h * 0.105f).roundToInt().coerceIn(44, 82)
        val footer = (h * 0.095f).roundToInt().coerceIn(40, 74)
        val margin = (w * 0.032f).roundToInt().coerceIn(14, 64)
        val columns = when {
            w >= 1100 -> 9
            w >= 760 -> 7
            else -> 5
        }
        val icon = minOf(w * 0.050f, h * 0.098f).roundToInt().toFloat().coerceIn(32f, 72f)
        val label = (icon * 0.285f).roundToInt().toFloat().coerceIn(12f, 22f)
        val contentH = (h - header - footer).coerceAtLeast(1).toFloat()
        val minRow = icon + label + 18f
        val rows = max(1, (contentH / minRow).toInt())
        val cellH = contentH / rows
        val cellW = (w - margin * 2).toFloat() / columns
        return Metrics(
            width = w,
            height = h,
            columns = columns,
            rows = rows,
            pageSize = columns * rows,
            marginX = margin,
            headerHeight = header,
            footerHeight = footer,
            iconSize = icon,
            labelTextSize = label,
            cellWidth = cellW,
            cellHeight = cellH,
            gridTop = header.toFloat(),
        )
    }

    fun closeBox(m: Metrics): Box {
        val size = max(36f, m.headerHeight * 0.58f)
        val right = (m.width - m.marginX).toFloat()
        val left = right - size
        val top = (m.headerHeight - size) / 2f
        return Box(left, top, right, top + size)
    }

    fun prevBox(m: Metrics): Box = pageBox(m, -1)

    fun nextBox(m: Metrics): Box = pageBox(m, 1)

    private fun pageBox(m: Metrics, direction: Int): Box {
        val bw = 54f
        val bh = 38f
        val cy = m.height - m.footerHeight / 2f
        val cx = m.width / 2f + direction * 132f
        return Box(cx - bw / 2f, cy - bh / 2f, cx + bw / 2f, cy + bh / 2f)
    }

    fun hit(
        m: Metrics,
        pageCount: Int,
        itemCountOnPage: Int,
        x: Int,
        y: Int,
    ): Hit {
        if (closeBox(m).contains(x, y)) return Hit.Close
        if (pageCount > 1) {
            if (prevBox(m).contains(x, y)) return Hit.Prev
            if (nextBox(m).contains(x, y)) return Hit.Next
        }
        if (x < m.marginX || x >= m.width - m.marginX) return Hit.None
        if (y < m.gridTop || y >= m.gridTop + m.cellHeight * m.rows) return Hit.None
        val col = ((x - m.marginX) / m.cellWidth).toInt()
        val row = ((y - m.gridTop) / m.cellHeight).toInt()
        if (col !in 0 until m.columns || row !in 0 until m.rows) return Hit.None
        val index = row * m.columns + col
        if (index < 0 || index >= itemCountOnPage.coerceAtMost(m.pageSize)) return Hit.None
        return Hit.App(index)
    }

    fun pageCount(totalApps: Int, pageSize: Int): Int {
        if (totalApps <= 0 || pageSize <= 0) return 1
        return ((totalApps + pageSize - 1) / pageSize).coerceAtLeast(1)
    }

    fun pageItemsStart(page: Int, pageSize: Int, totalApps: Int): Int {
        if (pageSize <= 0) return 0
        return (page.coerceAtLeast(0) * pageSize).coerceAtMost(totalApps.coerceAtLeast(0))
    }

    fun pageItemsCount(page: Int, pageSize: Int, totalApps: Int): Int {
        val total = totalApps.coerceAtLeast(0)
        val start = pageItemsStart(page, pageSize, total)
        return (total - start).coerceIn(0, pageSize.coerceAtLeast(0))
    }

    fun clampPage(page: Int, pageCount: Int): Int = page.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
}