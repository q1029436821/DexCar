package io.github.q1029436821.dexcar.spike

import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import io.github.q1029436821.dexcar.shizuku.shellQuote

/** Shell launch helpers used by the production car UI. */
object SpikeDisplay {
    internal data class LaunchResult(val ok: Boolean, val detail: String)

    internal fun componentLaunchCommand(
        displayId: Int,
        component: String,
        clearTask: Boolean = false,
    ): String {
        val flag = if (clearTask) "--activity-clear-task " else ""
        // 宿主自绘的页面（首页 / 最近任务面板）必须是全屏任务；不能继承上一次遗留的
        // freeform/分屏窗口模式，否则车机上会出现界面只占一块小窗、按钮难点的旧问题。
        return "am start $flag-n ${shellQuote(component)} --display $displayId --user 0 --windowingMode 1"
    }

    suspend fun amStartComponentOnDisplay(
        displayId: Int,
        component: String,
        clearTask: Boolean = false,
    ): String = amStart(componentLaunchCommand(displayId, component, clearTask)).detail

    internal fun launcherCommand(
        displayId: Int, component: String, freeform: Boolean = false, newFullscreenTask: Boolean = false,
    ): String =
        "am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER " +
            "-n ${shellQuote(component)} --display $displayId --user 0" + when {
                newFullscreenTask -> " --windowingMode 1 -f 0x18000000"
                freeform -> " --windowingMode 5"
                else -> ""
            }

    internal suspend fun amStartLauncherOnDisplay(
        displayId: Int, component: String, freeform: Boolean = false,
        newFullscreenTask: Boolean = false, canStart: () -> Boolean = { true },
    ): LaunchResult = amStart(launcherCommand(displayId, component, freeform, newFullscreenTask), canStart)

    private suspend fun amStart(command: String, canStart: () -> Boolean = { true }): LaunchResult {
        if (!ShizukuTools.isReady) return LaunchResult(false, "Shizuku 未就绪——跳过 shell 启动")
        var last = ""
        // HyperOS 上第一条 shell 命令偶尔被 Shizuku 以 "s0 was cancelled" 取消（服务刚唤醒），
        // 重试一次基本必成；不要因为一次抖动就判 D2 启动失败。
        repeat(2) { attempt ->
            if (!canStart()) return LaunchResult(false, "display launch retired")
            val r = runCatching {
                ShizukuTools.exec(command, 12_000, canStart)
            }
            if (r.isSuccess) {
                val out = r.getOrThrow()
                last = "$command → exit=${out.code} " +
                    "out=${out.out.take(700)} err=${out.err.take(300)}"
                if (out.ok) return LaunchResult(true, last)
            } else {
                last = "am start 异常（第 ${attempt + 1} 次）: ${r.exceptionOrNull()?.message}"
            }
            kotlinx.coroutines.delay(400)
        }
        return LaunchResult(false, last)
    }
}
