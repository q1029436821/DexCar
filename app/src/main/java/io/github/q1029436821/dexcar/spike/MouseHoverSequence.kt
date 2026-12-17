package io.github.q1029436821.dexcar.spike

/**
 * 鼠标 hover 注入的纯逻辑协议（无 Android 依赖，可 JVM 单测）。
 *
 * Android InputDispatcher 的 InputVerifier 按 (displayId, deviceId) 跟踪 hover 状态：
 *  - 指针未处于 hovering 时，必须先收到 HOVER_ENTER，之后才能接受 HOVER_MOVE；
 *  - 指针已处于 hovering 时，再发 HOVER_ENTER 会被判为
 *    "Invalid HOVER_ENTER event - pointers already hovering" 并整帧拒绝（injectInputEvent 返回 false）；
 *  - HOVER_EXIT 只在系统认为指针正在 hovering 时才被接受。
 *
 * 本地只需要记住“上一次 ENTER 成功之后系统侧应当处于 hovering”，但这套记录可能在
 * display 重建、进程/服务重绑或系统侧单独复位时与 InputVerifier 失配。因此：
 *  - 记录为已 hovering：先 MOVE；失败（系统侧可能已复位）再 EXIT 忽略失败 → ENTER → MOVE；
 *  - 记录为未 hovering：先 ENTER；失败（系统侧其实还 hovering，最常见的是旧版本每次
 *    都重发 ENTER 留下的粘滞状态）再 EXIT 复位 → ENTER → MOVE。若不做这一步，
 *    ENTER 会一直失败、每次点击都无法产生 hover，形成整段会话鼠标点击全部失败的粘滞故障。
 * 每次尝试的顺序与结果记录在 [Outcome.trace]，失败时回传日志便于区分“hover 哪一帧被拒”。
 */
internal object MouseHoverSequence {
    /**
     * 一次 hover 注入的结果。
     * [ok] 为 true 表示本次定位成功；[hovering] 是调用方下次调用前应记住的该 display 指针状态。
     * [trace] 是实际发送过的阶段与返回值（如 `enter=false,exit=true,enter=true,move=true`）。
     */
    data class Outcome(val ok: Boolean, val hovering: Boolean, val trace: String = "")

    /**
     * @param alreadyHovering 该 display 的指针是否已经处于 hovering（上一次 ENTER 成功之后）。
     * 注入动作本身抛异常按失败处理（runCatching）。
     */
    fun inject(
        alreadyHovering: Boolean,
        sendEnter: () -> Boolean,
        sendMove: () -> Boolean,
        sendExit: () -> Boolean,
    ): Outcome {
        val trace = ArrayList<String>(4)
        fun attempt(label: String, send: () -> Boolean): Boolean {
            val ok = runCatching(send).getOrDefault(false)
            trace += "$label=$ok"
            return ok
        }

        if (alreadyHovering) {
            if (attempt("move", sendMove)) return Outcome(ok = true, hovering = true, trace = trace.joinToString(","))
            // 系统侧指针已不在 hovering（或被系统复位）：先 EXIT 兜底复位，再按首次进入重试。
            attempt("exit", sendExit)
            if (!attempt("enter", sendEnter)) return Outcome(ok = false, hovering = false, trace = trace.joinToString(","))
            return Outcome(ok = attempt("move", sendMove), hovering = true, trace = trace.joinToString(","))
        }

        if (attempt("enter", sendEnter)) {
            return Outcome(ok = attempt("move", sendMove), hovering = true, trace = trace.joinToString(","))
        }
        // ENTER 失败说明系统侧可能仍处于 hovering，而本地记录已经丢失/被清空。
        // 直接用 EXIT 复位（系统没在 hovering 时 EXIT 会被拒绝，忽略即可），再完整走一轮 ENTER + MOVE。
        attempt("exit", sendExit)
        if (!attempt("enter", sendEnter)) return Outcome(ok = false, hovering = false, trace = trace.joinToString(","))
        return Outcome(ok = attempt("move", sendMove), hovering = true, trace = trace.joinToString(","))
    }

    /**
     * 生成给宿主的返回值：定位成功才是 "OK"，否则 "ERR <原因> [hover <阶段轨迹>]"
     * （与 SpikeShell 其它方法的返回值约定一致）。
     */
    fun reply(outcome: Outcome, error: String): String {
        if (outcome.ok) return "OK"
        val reason = error.ifBlank { "mouse hover inject failed" }
        return if (outcome.trace.isBlank()) "ERR $reason" else "ERR $reason [hover ${outcome.trace}]"
    }

    fun reply(injected: Boolean, error: String): String =
        if (injected) "OK" else "ERR " + error.ifBlank { "mouse hover inject failed" }
}
