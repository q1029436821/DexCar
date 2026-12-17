package io.github.q1029436821.dexcar.carui

/**
 * 车机返回键的应用退出兜底策略（纯逻辑，可 JVM 单测）。
 *
 * 第一次返回键仍然只下发 KEYCODE_BACK，把返回行为交给应用自己处理；
 * 只有用户在 [DOUBLE_PRESS_WINDOW_MS] 内再次按返回，才视为明确要求关闭
 * 副屏当前前台应用。注入第二次返回键后再等待 [SETTLE_DELAY_MS]，若应用
 * 仍然停在副屏最上层（不响应返回键、只弹“再按一次退出”等），才调用
 * DexWindowControl.closeForeground 做受控关闭，避免每次返回都强杀应用。
 */
internal object DexBackExitPolicy {
    const val DOUBLE_PRESS_WINDOW_MS = 900L
    const val SETTLE_DELAY_MS = 450L

    fun isSecondPress(lastPressAt: Long, now: Long): Boolean =
        lastPressAt > 0L && now >= lastPressAt && now - lastPressAt <= DOUBLE_PRESS_WINDOW_MS
}
