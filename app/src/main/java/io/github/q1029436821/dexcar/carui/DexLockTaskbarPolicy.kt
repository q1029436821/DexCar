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
    ): Boolean = when {
        !projectionActive || displayId <= 0 -> false
        desktopVisible && nativeNavBarVisible -> false
        keyguardShowing || deviceLocked || interactive == false -> true
        settledUnlocked -> false
        else -> currentlyVisible
    }
}
