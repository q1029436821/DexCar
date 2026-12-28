package io.github.q1029436821.dexcar.carui

import android.content.Context
import android.util.Base64
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 把当前自由窗口「缩小到任务栏」。
 *
 * One UI 9 的原生 DeX 最小化入口藏在系统服务 IMultiTaskingBinder.minimizeTaskById()，调用方需要
 * MANAGE_ACTIVITY_TASKS 权限；DexCar 自己是普通应用拿不到，但 Shizuku 的 shell 身份（uid 2000）有。
 * 所以 APK 自带一个 3KB 的微型 dex（assets/dexcar_task_helper.dex），第一次用时释放到
 * /data/local/tmp，再由 Shizuku 以 `CLASSPATH=... app_process ... TaskBinderCli minimize <taskId>`
 * 的方式调用。任务最小化后仍在最近任务里，点任务栏图标走现有 `am task focus` 即可还原。
 */
internal object DexTaskBinder {
    private const val HELPER_PATH = "/data/local/tmp/dexcar_task_helper_v1.dex"
    private const val HELPER_CLASS = "io.github.q1029436821.dexcar.helper.TaskBinderCli"
    private const val ASSET_NAME = "dexcar_task_helper.dex"

    @Volatile
    private var helperBase64: String? = null
    private val installed = AtomicBoolean(false)

    fun init(context: Context) {
        if (helperBase64 != null) return
        runCatching {
            context.applicationContext.assets.open(ASSET_NAME).use { input ->
                helperBase64 = Base64.encodeToString(input.readBytes(), Base64.NO_WRAP)
            }
        }
    }

    /** 生成 shell 命令；[base64] 为空表示 helper 已释放过，只执行短命令。 */
    internal fun buildCommand(taskId: Int, base64: String?): String {
        val exec = "CLASSPATH=$HELPER_PATH app_process /system/bin $HELPER_CLASS minimize $taskId"
        if (base64.isNullOrBlank()) return exec
        return "[ -f $HELPER_PATH ] || { printf %s '$base64' | base64 -d > $HELPER_PATH; chmod 644 $HELPER_PATH; }; $exec"
    }

    /** 供应用脚本/测试断言命令形态用。 */
    internal fun isSuccess(code: Int, out: String): Boolean =
        code == 0 && out.contains("minimize=true")

    suspend fun minimizeTask(taskId: Int): Boolean {
        if (taskId <= 0) return false
        val b64 = helperBase64
        if (installed.get()) {
            val short = runCatching {
                ShizukuTools.exec(buildCommand(taskId, null), 6_000)
            }.getOrNull()
            if (short != null && isSuccess(short.code, short.out)) return true
            // helper 文件被系统清理/替换时退回完整安装命令重试一次
            installed.set(false)
        }
        val fullData = b64 ?: return false
        val full = runCatching {
            ShizukuTools.exec(buildCommand(taskId, fullData), 8_000)
        }.getOrNull() ?: return false
        val ok = isSuccess(full.code, full.out)
        if (ok) installed.set(true)
        DexCarRepo.log(
            "DEX: task_binder minimize task=$taskId ok=$ok code=${full.code} out=${full.out.take(80)}" +
                if (full.err.isNotBlank()) " err=${full.err.take(80)}" else "",
        )
        return ok
    }
}