package io.github.q1029436821.dexcar.carui

import kotlin.math.roundToInt

/**
 * DeX 虚拟屏密度：按短边 720px = 160dpi 的基准做等比换算。
 *
 * 之前用 `宽 × 420 / 1920`，1280×720 会得到 280dpi，逻辑宽度只有约 731dp，
 * 最小宽度跌破 600dp，百度地图等应用就会退化成手机布局；同时不同小组件对
 * density 的换算方式不同，字体会一大一小。
 *
 * 这里保持逻辑画布约 1280×720dp（720p→160、1080p→240、1440p→320、4K→480），
 * 应用内布局、字体与小组件都按宽屏标准密度渲染。DeX 桌面图标大小仍可在
 * 三星 DeX 的「屏幕缩放」里单独调整。
 */
internal object DexDisplayDensity {
    fun forDisplay(width: Int, height: Int): Int {
        val shortSide = minOf(width, height).coerceAtLeast(1)
        return (shortSide * 160.0 / 720.0).roundToInt().coerceIn(120, 480)
    }
}
