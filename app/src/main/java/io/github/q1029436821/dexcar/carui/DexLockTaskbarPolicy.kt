package io.github.q1029436821.dexcar.carui

/**
 * 锁屏补位底部任务栏的纯状态机。
 *
 * 0.3.0.37 起不再补顶部状态栏（用户明确不需要），只保留底部任务栏：
 * - 投影会话存活且虚拟屏有效时，只要手机处于锁屏/息屏/设备锁定，任务栏就立即显示；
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
    ): Boolean = when {
        !projectionActive || displayId <= 0 -> false
        keyguardShowing || deviceLocked || interactive == false -> true
        settledUnlocked -> false
        else -> currentlyVisible
    }
}
