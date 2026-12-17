package io.github.q1029436821.dexcar.carui

import kotlin.math.roundToInt

/**
 * DeX 虚拟屏密度：按短边 720px = 180dpi 的基准做等比换算。
 *
 * 之前 720p 用 160dpi（含「宽 × 420 / 1920」曾到 280dpi），160dpi 下三星 DeX 桌面
 * 的小组件和系统文字明显偏小；而 280dpi 逻辑宽度跌到约 731dp，百度地图等会退化成
 * 手机布局。现在统一按短边 / 4 计算：720p→180、1080p→270、1440p→360、4K→480
 * （上限 480），最短边逻辑宽度保持 640dp 以上，仍是宽屏桌面布局，同时系统桌面
 * 元素和小组件文字比 160dpi 放大约 12.5%。
 *
 * 三星 DeX 桌面的图标/小组件由 SecondaryLauncher 托管，字体由虚拟屏 densityDpi
 * 决定，改 DexCar 自己的 Compose fontSize 不会影响它。
 */
internal object DexDisplayDensity {
    fun forDisplay(width: Int, height: Int): Int {
        val shortSide = minOf(width, height).coerceAtLeast(1)
        return (shortSide * 180.0 / 720.0).roundToInt().coerceIn(120, 480)
    }
}
