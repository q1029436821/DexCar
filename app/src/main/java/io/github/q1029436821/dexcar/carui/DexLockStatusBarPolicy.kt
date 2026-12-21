package io.github.q1029436821.dexcar.carui

/**
 * 锁屏状态栏补位的纯状态机。
 *
 * 0.3.0.31 在锁屏期间用 0 亮度保活虚拟屏后，三星 DeX SystemUI 会隐藏顶部状态栏，
 * 只有手机解锁才恢复。这里在手机锁屏时显示 DexCar 自己的状态栏，解锁稳定后再收起：
 * - 锁屏/设备锁定立刻显示，不等待亮度恢复流程；
 * - 解锁要等 [settledUnlocked]（USER_PRESENT 或稳定超过 800ms），避免 WAKEUP 后
 *   Keyguard 状态短暂滞后导致补位条刚出现就消失、或解锁瞬间残留；
 * - 会话/虚拟屏销毁时无论锁屏状态如何都必须收起。
 */
internal object DexLockStatusBarPolicy {
    fun nextVisible(
        currentlyVisible: Boolean,
        projectionActive: Boolean,
        displayId: Int,
        keyguardShowing: Boolean,
        deviceLocked: Boolean,
        settledUnlocked: Boolean,
    ): Boolean = when {
        !projectionActive || displayId <= 0 -> false
        keyguardShowing || deviceLocked -> true
        settledUnlocked -> false
        else -> currentlyVisible
    }
}
