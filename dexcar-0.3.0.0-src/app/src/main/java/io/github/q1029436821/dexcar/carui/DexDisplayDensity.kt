package io.github.q1029436821.dexcar.carui

import kotlin.math.roundToInt

/**
 * DeX 虚拟屏密度：按短边 720px ≈ 180dpi 的基准做等比换算，并保证任务栏之上的
 * 有效窗口最短边仍然 ≥600dp。
 *
 * 之前 720p 用 160dpi（含「宽 × 420 / 1920」曾到 280dpi），160dpi 下三星 DeX 桌面
 * 的小组件和系统文字明显偏小；而 280dpi 逻辑宽度跌到约 731dp，百度地图等会退化成
 * 手机布局。现在统一按短边 / 4 计算：1080p→270、1440p→360、4K→480（上限 480）。
 *
 * 720p 特例：DeX 任务栏实测固定 56px，全屏应用 mAppBounds 高只有 720-56=664px。
 * 180dpi 下 664/1.125=590dp，低于 Android 的 sw600dp 平板分界，微信等应用会退回
 * 被拉伸的手机竖屏布局（实机 0.3.0.14 日志已确认 1280x720 dpi=180）。因此 720p 档
 * 按 (短边-56px) 仍留出 600dp 计算密度上限，再向下取整到 10 的倍数（720p→170dpi，
 * 664/1.0625=625dp），既保住平板布局又尽量不明显缩小桌面字体。
 *
 * 三星 DeX 桌面的图标/小组件由 SecondaryLauncher 托管，字体由虚拟屏 densityDpi
 * 决定，改 DexCar 自己的 Compose fontSize 不会影响它。
 */
internal object DexDisplayDensity {
    private const val TASKBAR_PX = 56f
    private const val MIN_CONTENT_DP = 600f

    fun forDisplay(width: Int, height: Int): Int {
        val shortSide = minOf(width, height).coerceAtLeast(1)
        val base = shortSide * 180.0 / 720.0
        // 任务栏占掉底部 56px 后的最短边仍需 ≥600dp；仅在 720p 这类小短边档触发。
        val contentPx = (shortSide - TASKBAR_PX).coerceAtLeast(shortSide * 0.5f)
        val cap = contentPx * 160.0 / MIN_CONTENT_DP
        val dpi = minOf(base, cap)
        // 1080p/1440p/4K 的 base 已是 10 的倍数且低于 cap；720p 177→170。
        val rounded = if (dpi < base - 0.5) (dpi / 10.0).toInt() * 10.0 else dpi.roundToInt().toDouble()
        return rounded.coerceIn(120.0, 480.0).roundToInt()
    }
}