package io.github.q1029436821.dexcar.carui

/**
 * DeX 虚拟屏的显示状态（不含任何悬浮界面）。
 *
 * [desktopVisible] 表示三星原生 DeX 桌面是否在最前，供壁纸合成与桌面长按手势判断。
 */
internal object DexDisplayState {
    @Volatile
    var desktopVisible: Boolean = true
        private set

    fun setDesktopVisible(value: Boolean) {
        desktopVisible = value
    }
}
