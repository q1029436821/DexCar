package io.github.q1029436821.dexcar.spike

/**
 * 鼠标 hover 注入的纯逻辑协议（无 Android 依赖，可 JVM 单测）。
 *
 * Android InputDispatcher 对注入的鼠标指针维护 hover 状态：
 *  - 指针未处于 hovering 时，必须先收到 HOVER_ENTER，之后才能接受 HOVER_MOVE；
 *  - 指针已处于 hovering 时，再发 HOVER_ENTER 会被判为
 *    "Invalid HOVER_ENTER event - pointers already hovering" 并整帧拒绝（injectInputEvent 返回 false）。
 * 因此 hover 不能每次都是 ENTER + MOVE：同一个 display 上只有第一次需要 ENTER + MOVE，
 * 之后定位只发 HOVER_MOVE；系统侧状态与记录不一致时用 HOVER_EXIT 复位后重试一轮。
 */
internal object MouseHoverSequence {
    /**
     * 一次 hover 注入的结果。
     * [ok] 为 true 表示本次定位成功；[hovering] 是调用方下次调用前应记住的该 display 指针状态。
     */
    data class Outcome(val ok: Boolean, val hovering: Boolean)

    /**
     * @param alreadyHovering 该 display 的指针是否已经处于 hovering（上一次 ENTER 成功之后）。
     * 注入动作本身抛异常按失败处理（runCatching）。
     *  - 未 hovering：先发 ENTER；ENTER 失败立即返回，不注入后续帧。ENTER 成功后发 MOVE：
     *    此时系统侧指针已进入 hovering，所以即使 MOVE 失败，[Outcome.hovering] 也为 true。
     *  - 已 hovering：只发 MOVE，不再重复 ENTER。MOVE 失败说明系统状态与记录不一致，
     *    尽力发一帧 HOVER_EXIT 复位（失败忽略），再按“首次进入”重试一轮 ENTER + MOVE。
     */
    fun inject(
        alreadyHovering: Boolean,
        sendEnter: () -> Boolean,
        sendMove: () -> Boolean,
        sendExit: () -> Boolean,
    ): Outcome {
        if (!alreadyHovering) {
            if (!attempt(sendEnter)) return Outcome(ok = false, hovering = false)
            return Outcome(ok = attempt(sendMove), hovering = true)
        }
        if (attempt(sendMove)) return Outcome(ok = true, hovering = true)
        // 系统侧指针已不在 hovering（或被系统复位）：先 EXIT 兜底复位，再按首次进入重试。
        attempt(sendExit)
        if (!attempt(sendEnter)) return Outcome(ok = false, hovering = false)
        return Outcome(ok = attempt(sendMove), hovering = true)
    }

    private fun attempt(send: () -> Boolean): Boolean = runCatching(send).getOrDefault(false)

    /**
     * 生成给宿主的返回值：定位成功才是 "OK"，否则 "ERR <原因>"
     * （与 SpikeShell 其它方法的返回值约定一致）。
     */
    fun reply(injected: Boolean, error: String): String =
        if (injected) "OK" else "ERR " + error.ifBlank { "mouse hover inject failed" }
}
