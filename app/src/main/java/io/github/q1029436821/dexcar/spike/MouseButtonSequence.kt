package io.github.q1029436821.dexcar.spike

/**
 * 鼠标按键四阶段注入协议（DOWN → BUTTON_PRESS → BUTTON_RELEASE → UP）的纯逻辑编排，
 * 无 Android 依赖，可 JVM 单测。
 *
 * 规则：
 * - 每个阶段返回 null 表示成功，返回非空字符串表示失败原因；抛异常也按失败处理并转成原因
 * - 四个阶段的结果都要检查，任一阶段失败即本次按键失败；失败时报告「第一个失败阶段」及其
 *   自己的原因（不会被后续阶段的错误覆盖）
 * - DOWN 失败：后续阶段一概不发
 * - DOWN 已成功：无论中间阶段是否失败，都必须继续把 PRESS / RELEASE / UP 尽力发完，
 *   尤其是 UP 必须补发，避免系统侧鼠标按键残留按下状态
 * - 只有四个阶段全部成功才返回 OK
 */
internal object MouseButtonSequence {
    enum class Stage { DOWN, PRESS, RELEASE, UP }

    data class Outcome(
        val ok: Boolean,
        val failedStage: Stage?,
        /** 第一个失败阶段自己的失败原因。 */
        val failedReason: String,
        /** DOWN 成功后是否发出过 UP（清理帧）。 */
        val upSent: Boolean,
        val upOk: Boolean,
    )

    fun run(
        sendDown: () -> String?,
        sendPress: () -> String?,
        sendRelease: () -> String?,
        sendUp: () -> String?,
    ): Outcome {
        val downError = capture(sendDown)
        if (downError != null) {
            return Outcome(ok = false, failedStage = Stage.DOWN, failedReason = downError, upSent = false, upOk = false)
        }
        val pressError = capture(sendPress)
        val releaseError = capture(sendRelease)
        // DOWN 已注入：后续阶段全部尽力发完，UP 一定要尝试，防止按钮卡在按下状态。
        val upError = capture(sendUp)
        val upOk = upError == null
        return when {
            pressError != null ->
                Outcome(ok = false, failedStage = Stage.PRESS, failedReason = pressError, upSent = true, upOk = upOk)
            releaseError != null ->
                Outcome(ok = false, failedStage = Stage.RELEASE, failedReason = releaseError, upSent = true, upOk = upOk)
            upError != null ->
                Outcome(ok = false, failedStage = Stage.UP, failedReason = upError, upSent = true, upOk = false)
            else -> Outcome(ok = true, failedStage = null, failedReason = "", upSent = true, upOk = true)
        }
    }

    /**
     * 为 BUTTON_PRESS / BUTTON_RELEASE 事件设置 actionButton（Android @hide 方法
     * `MotionEvent.setActionButton(int)` 的反射调用）。
     *
     * 设置成功返回 null；反射不可用、调用抛异常都返回失败原因，由调用方计入对应阶段失败。
     * 返回失败时调用方不应发送这一帧未正确设置的事件，但后续 RELEASE / UP 清理必须照常执行。
     */
    fun configureActionButton(button: Int, setter: (Int) -> Unit): String? = try {
        setter(button)
        null
    } catch (t: Throwable) {
        "setActionButton 失败: ${t.javaClass.simpleName}: ${t.message}"
    }

    private fun capture(send: () -> String?): String? = try {
        send()
    } catch (t: Throwable) {
        "${t.javaClass.simpleName}: ${t.message}"
    }

    /** 生成给宿主的返回值：四阶段全成功才是 "OK"，否则 "ERR button <阶段> failed: <该阶段原因>"。 */
    fun reply(outcome: Outcome): String {
        if (outcome.ok) return "OK"
        val stage = outcome.failedStage?.name ?: "?"
        val reason = outcome.failedReason.ifBlank { "inject failed" }
        return "ERR button $stage failed: $reason"
    }
}