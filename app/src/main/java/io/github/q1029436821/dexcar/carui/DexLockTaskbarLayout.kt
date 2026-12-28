package io.github.q1029436821.dexcar.carui

import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 锁屏底部任务栏的像素布局（纯逻辑，可直接 JVM 单测）。
 *
 * 左侧三键与原生 DeX 任务栏保持同一网格：[dexTaskbarNavAt] 仍负责 0..181 的三键判定；
 * 应用图标从 [ICON_START_X] 开始按固定单元格排布，右侧留出时钟/快捷区避免图标被裁切。
 * 绘制与命中测试共用这里的 metrics/capacity，保证“看到的图标”和“点到的图标”完全一致。
 */
internal object DexLockTaskbarLayout {
    /** 与 dexTaskbarNavAt 的后边界一致：x < 182 属于 Recents/Home/Back。 */
    const val NAV_END_X = 182
    const val ICON_START_X = 196
    const val MAX_VISIBLE_ICONS = 10
    /** 应用抽屉按钮放在右侧预留区中央；太窄的屏（非正常 DeX）不画，避免和三键重叠。 */
    const val MIN_WIDTH_FOR_APPS_BUTTON = 320

    data class IconMetrics(
        val iconSize: Int,
        val cellWidth: Int,
        val inset: Int,
    )

    fun metrics(barHeightPx: Int): IconMetrics {
        val h = barHeightPx.coerceIn(36, 160)
        val icon = (h * 0.68f).roundToInt().coerceIn(24, 56)
        val cell = icon + max(12, (h * 0.20f).roundToInt())
        return IconMetrics(iconSize = icon, cellWidth = cell, inset = (cell - icon) / 2)
    }

    /** 右侧时钟/快捷区预留宽度（px）：宽屏按 8%，窄屏至少 72px 但不超过屏宽 1/3。 */
    fun rightReserve(screenWidthPx: Int, barHeightPx: Int): Int {
        if (screenWidthPx <= 0) return 0
        val preferred = max(72, (screenWidthPx * 0.08f).roundToInt())
        return preferred.coerceAtMost(screenWidthPx / 3)
    }

    fun capacity(screenWidthPx: Int, barHeightPx: Int): Int {
        if (screenWidthPx <= ICON_START_X) return 0
        val m = metrics(barHeightPx)
        val usable = screenWidthPx - rightReserve(screenWidthPx, barHeightPx) - ICON_START_X
        if (usable < m.iconSize) return 0
        return (usable / m.cellWidth).coerceIn(0, MAX_VISIBLE_ICONS)
    }

    fun appsButtonCenterX(screenWidthPx: Int, barHeightPx: Int): Int {
        if (screenWidthPx < MIN_WIDTH_FOR_APPS_BUTTON) return -1
        return screenWidthPx - rightReserve(screenWidthPx, barHeightPx) / 2
    }

    /** 应用抽屉按钮命中区：比图标本体略宽，方便车机触屏点按；不侵占右侧最后图标格。 */
    fun isAppsButtonAt(x: Int, screenWidthPx: Int, barHeightPx: Int): Boolean {
        val cx = appsButtonCenterX(screenWidthPx, barHeightPx)
        if (cx <= 0) return false
        val half = max(metrics(barHeightPx).iconSize / 2 + 6, 24)
        return kotlin.math.abs(x - cx) <= half
    }

    fun itemLeft(index: Int, barHeightPx: Int): Int {
        if (index < 0) return ICON_START_X
        return ICON_START_X + index * metrics(barHeightPx).cellWidth
    }

    fun itemIndexAt(
        x: Int,
        screenWidthPx: Int,
        barHeightPx: Int,
        itemCount: Int,
    ): Int? {
        if (x < ICON_START_X || x >= screenWidthPx || itemCount <= 0) return null
        val cap = min(itemCount, capacity(screenWidthPx, barHeightPx))
        if (cap <= 0) return null
        val idx = (x - ICON_START_X) / metrics(barHeightPx).cellWidth
        return idx.takeIf { it in 0 until cap }
    }
}