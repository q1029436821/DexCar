package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.shizuku.ExecResult
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 车机语音键：优先在车机当前可见的虚拟屏上拉起三星 Bixby 语音；其余机型回退到系统默认助手。
 *
 * 车机 CarPlay/iAP2 的语音键到达时，手机屏幕通常处于锁屏黑屏状态，用户只能看到车机画面。
 * 所以这里必须带着目标 displayId 启动：有全屏地图时用地图副屏，否则用 DeX 副屏，
 * 不能再用默认的 display 0（否则 Bixby 只会出现在手机自己的屏幕上）。
 */
internal object CarVoiceAssistant {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 三星 Bixby 公开的耳机语音命令入口；以 Activity 方式启动会直接打开 Bixby 语音输入界面。 */
    internal const val BIXBY_VOICE_COMPONENT =
        "com.samsung.android.bixby.agent/com.samsung.android.bixby.receiver.HeadSetReceiver"

    internal fun bixbyStartCommand(displayId: Int): String {
        val target = displayId.coerceAtLeast(0)
        return "am start --display $target -n $BIXBY_VOICE_COMPONENT -a android.intent.action.VOICE_COMMAND"
    }

    /** 非三星或无 Bixby 时的回退：把系统语音助手请求发到目标屏。 */
    internal fun fallbackAssistCommand(displayId: Int): String {
        val target = displayId.coerceAtLeast(0)
        return "input -d $target keyevent 231"
    }

    internal fun bixbyRejected(result: ExecResult): Boolean {
        val text = (result.out + "\n" + result.err).lowercase()
        if (!result.ok) return true
        return "exception" in text || "permission denial" in text ||
            "error:" in text || "does not exist" in text
    }

    fun wake(displayId: Int, isCurrent: () -> Boolean) {
        scope.launch {
            if (!isCurrent()) return@launch
            if (!ShizukuTools.isReady) {
                DexCarRepo.log("VOICE-KEY: 无法唤醒语音助手：Shizuku 未就绪")
                return@launch
            }
            val target = displayId.coerceAtLeast(0)
            if (!isCurrent()) return@launch
            val bixby = runCatching { ShizukuTools.exec(bixbyStartCommand(target), 4000) }
                .onFailure { DexCarRepo.log("VOICE-KEY: Bixby 请求异常：${it.javaClass.simpleName}: ${it.message}") }
                .getOrNull()
            if (bixby != null && !bixbyRejected(bixby)) {
                DexCarRepo.log(
                    "VOICE-KEY: Bixby 语音请求 display=$target exit=${bixby.code} " +
                        "out=${bixby.out.trim().take(160)}",
                )
                return@launch
            }
            if (!isCurrent()) return@launch
            val detail = bixby?.let { "exit=${it.code} err=${(it.err.ifBlank { it.out }).trim().take(160)}" } ?: "none"
            runCatching { ShizukuTools.exec(fallbackAssistCommand(target), 3000) }
                .onSuccess {
                    DexCarRepo.log(
                        "VOICE-KEY: 回退系统语音助手 display=$target exit=${it.code} " +
                            "bixby=$detail err=${it.err.trim().take(160)}",
                    )
                }
                .onFailure { DexCarRepo.log("VOICE-KEY: 系统语音助手请求失败：${it.message}") }
        }
    }
}
