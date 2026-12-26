package io.github.q1029436821.dexcar.carui

/**
 * 锁屏补位底部任务栏的纯状态机。
 *
 * 0.3.0.37 起不再补顶部状态栏（用户明确不需要），只保留底部任务栏：
 * - 投影会话存活且副屏顶层是桌面（SecondaryLauncher）且确认三星原生 NAVIGATION_BAR_PANEL 可见时，
 *   收起补位栏交还原生 DeX 任务栏；若原生任务栏不可见则降级保留补位栏，避免底部无任务栏。
 * - 其余情况下只要手机处于锁屏/息屏/设备锁定，任务栏就立即显示；
 * - 解锁稳定（USER_PRESENT 或稳定解锁超过宽限期）后才收起，交还三星原生 DeX 任务栏；
 * - 解锁瞬间 keyguard 状态可能短暂滞后，保持上一次可见性，避免任务栏闪一下消失。
 */
internal object DexLockTaskbarPolicy {
    /**
     * 原生底栏可见性防抖：锁屏/切换瞬间 Samsung 可能只在窗口采样里闪现
     * NavigationBar，如果立刻把它当成“原生栏已显示”会收起补位栏。确认帧默认要求
     * 连续 3 次采样为 true；一旦已确认显示，1 次 false 就立刻恢复补位栏。
     */
    class NativeNavBarStability(
        private val stableTrueSamples: Int = 3,
        private val stableFalseSamples: Int = 1,
    ) {
        private var lastRaw: Boolean? = null
        private var streak = 0
        private var stable = false

        fun observe(raw: Boolean): Boolean {
            if (raw == lastRaw) streak++ else {
                lastRaw = raw
                streak = 1
            }
            val needed = if (raw) stableTrueSamples else stableFalseSamples
            if (streak >= needed) stable = raw
            return stable
        }

        fun reset() {
            lastRaw = null
            streak = 0
            stable = false
        }

        val current: Boolean get() = stable
    }

    fun nextVisible(
        currentlyVisible: Boolean,
        projectionActive: Boolean,
        displayId: Int,
        keyguardShowing: Boolean,
        deviceLocked: Boolean,
        interactive: Boolean?,
        settledUnlocked: Boolean,
        desktopVisible: Boolean = false,
        nativeNavBarVisible: Boolean = false,
    ): Boolean {
        val lockedOrScreenOff = keyguardShowing || deviceLocked || interactive == false
        return when {
            !projectionActive || displayId <= 0 -> false
            // 锁屏时三星原生任务栏会被隐藏，窗口 dump 里偶尔残留 NAVIGATION_BAR_PANEL 的
            // 瞬时/假阳性记录；此时绝不能收起补位栏把底部交给一个看不见的原生栏。
            desktopVisible && nativeNavBarVisible && !lockedOrScreenOff -> false
            lockedOrScreenOff -> true
            settledUnlocked -> false
            else -> currentlyVisible
        }
    }
}
