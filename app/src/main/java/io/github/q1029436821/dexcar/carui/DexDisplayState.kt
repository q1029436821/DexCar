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

    /**
     * 宿主自己“打开多任务中心”的时间戳：多任务中心的开关语义不能只靠 dumpsys 判定。
     * 窗口 dump 偶尔截断/延迟时 taskSwitcherVisible 会滞后，用户紧接着再点一次 Recents
     * 就会被当成“还没打开”，于是又开一次 —— 表现就是“打开了收不回去”。
     * 所以这里额外记一个自洽的时间窗口：[recentsLikelyOpen] 为 true 时一律按“要收起”处理。
     */
    @Volatile
    private var recentsOpenedAt: Long = 0L

    fun markRecentsOpen() {
        recentsOpenedAt = System.currentTimeMillis()
    }

    fun markRecentsClosed() {
        recentsOpenedAt = 0L
    }

    /** 距宿主上次标记“已打开多任务中心”过去了多少毫秒；未标记返回 -1。 */
    val recentsOpenedForMs: Long
        get() {
            val at = recentsOpenedAt
            return if (at == 0L) -1L else System.currentTimeMillis() - at
        }

    val recentsLikelyOpen: Boolean
        get() {
            val at = recentsOpenedAt
            return at != 0L && System.currentTimeMillis() - at < RECENTS_TOGGLE_WINDOW_MS
        }

    fun setDesktopVisible(value: Boolean) {
        if (value) {
            // 桌面真正在前时覆盖面板必然已收起，避免旧的面板状态卡住底部触摸路由。
            notificationShadeVisible = false
            taskSwitcherVisible = false
            // 多任务中心也确实关掉了：清掉开关记账，下一次点击 Recents 才是“打开”而不是“收起”。
            markRecentsClosed()
        }
        desktopVisible = value
    }

    fun setOverlays(notificationShade: Boolean, taskSwitcher: Boolean) {
        notificationShadeVisible = notificationShade
        taskSwitcherVisible = taskSwitcher
        if (taskSwitcher) markRecentsOpen()
    }

    const val RECENTS_TOGGLE_WINDOW_MS = 60_000L
}
