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

    /** 通知/快捷设置/媒体面板正在副屏最前：此时底部 56px 属于面板内容，不能再被任务栏手势吞掉。 */
    @Volatile
    var notificationShadeVisible: Boolean = false
        private set

    /** DeX 原生多任务中心（Task Switcher）覆盖窗口是否可见。 */
    @Volatile
    var taskSwitcherVisible: Boolean = false
        private set

    fun setDesktopVisible(value: Boolean) {
        if (value) {
            // 桌面真正在前时覆盖面板必然已收起，避免旧的面板状态卡住底部触摸路由。
            notificationShadeVisible = false
            taskSwitcherVisible = false
        }
        desktopVisible = value
    }

    fun setOverlays(notificationShade: Boolean, taskSwitcher: Boolean) {
        notificationShadeVisible = notificationShade
        taskSwitcherVisible = taskSwitcher
    }
}
