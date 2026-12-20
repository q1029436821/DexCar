package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import kotlin.math.roundToInt

/**
 * DeX 连接后的百度地图自动布局。
 *
 * 车机是 1280x720 横屏：左侧保留约 1/3 桌面（时钟、音乐卡片、图标），
 * 百度地图固定在右侧约 2/3、底边贴到任务栏上沿，与用户手动摆好的位置一致。
 * 坐标按实际副屏分辨率与任务栏高度换算，不写死 1280x720。
 */
internal object DexAutoMap {
    const val PACKAGE = "com.baidu.BaiduMap"
    /** 右侧地图窗口左边缘占屏宽比例（对应 1280 宽下约 416px，宽约 864px）。 */
    const val LEFT_RATIO = 0.325f
    private const val TAG = "DEX-AUTO"

    data class TargetBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

    data class LaunchResult(val started: Boolean, val notInstalled: Boolean, val detail: String)

    /** 纯逻辑：计算百度地图在副屏上的目标窗口边界（像素）。 */
    fun targetBounds(screenW: Int, screenH: Int, taskbar: Int): TargetBounds {
        val w = screenW.coerceAtLeast(320)
        val h = screenH.coerceAtLeast(240)
        val safeBar = taskbar.coerceIn(0, h / 2)
        val bottom = (h - safeBar).coerceAtLeast(h / 2)
        val left = (w * LEFT_RATIO).roundToInt().coerceIn(0, (w - w / 2).coerceAtLeast(0))
        return TargetBounds(left = left, top = 0, right = w, bottom = bottom)
    }

    /** 当前 freeform 任务是否已经落在右侧目标区域（允许系统几像素取整误差）。 */
    fun matches(task: DexWindowControl.DeckTask, target: TargetBounds, tolerance: Int = 8): Boolean =
        task.left in (target.left - tolerance)..(target.left + tolerance) &&
            task.top in (target.top - tolerance)..(target.top + tolerance) &&
            task.right in (target.right - tolerance)..(target.right + tolerance) &&
            task.bottom in (target.bottom - tolerance)..(target.bottom + tolerance)

    fun isResizableMode(mode: String?): Boolean =
        mode == null || mode == "freeform" || mode == "multi-window"

    /** 在副屏冷启动百度地图，显式使用 freeform，保证后续 `am task resize` 可生效。 */
    suspend fun launch(displayId: Int, packageName: String = PACKAGE): LaunchResult {
        val resolve = runCatching {
            ShizukuTools.exec(
                "cmd package resolve-activity --brief -a android.intent.action.MAIN " +
                    "-c android.intent.category.LAUNCHER $packageName",
                4_000,
            ).out
        }.getOrDefault("")
        val comp = resolve.lineSequence().map { it.trim() }
            .lastOrNull { it.contains('/') && !it.contains(' ') && it.startsWith(packageName) }
        if (comp == null) {
            val installed = runCatching {
                ShizukuTools.exec("pm list packages $packageName", 3_000).out
            }.getOrDefault("").lineSequence().any { it.trim() == "package:$packageName" }
            if (!installed) {
                return LaunchResult(false, true, "未安装 $packageName")
            }
        }
        val cmd = if (comp != null) {
            "am start --display $displayId --user 0 --windowingMode 5 -n $comp"
        } else {
            "am start --display $displayId --user 0 --windowingMode 5 " +
                "-a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p $packageName"
        }
        val result = runCatching { ShizukuTools.exec(cmd, 8_000) }.getOrNull()
        val out = result?.out.orEmpty()
        val err = result?.err.orEmpty()
        val failed = result == null || result.code != 0 ||
            out.contains("Error:") || out.contains("Error type") ||
            err.contains("Exception", ignoreCase = true) || err.contains("Error", ignoreCase = true)
        val detail = "launch pkg=$packageName display=$displayId comp=${comp ?: "implicit"} " +
            "exit=${result?.code} out=${out.trim().replace('\n', ' ').take(120)} " +
            "err=${err.trim().replace('\n', ' ').take(100)}"
        return LaunchResult(started = !failed, notInstalled = false, detail = detail)
    }

    /**
     * 把百度地图任务固定到右侧目标区域。
     * 返回 null 表示已经就位/当前模式不可 resize（例如用户手动最大化）；否则返回日志行。
     */
    suspend fun pin(task: DexWindowControl.DeckTask, target: TargetBounds): String? {
        if (!isResizableMode(task.mode)) return null
        if (matches(task, target)) return null
        val result = runCatching {
            ShizukuTools.exec(
                "am task resize ${task.taskId} ${target.left} ${target.top} ${target.right} ${target.bottom}",
                4_000,
            )
        }.getOrNull()
        val out = result?.out.orEmpty().trim().replace('\n', ' ')
        val err = result?.err.orEmpty().trim().replace('\n', ' ')
        val failed = result == null || result.code != 0 || err.isNotEmpty()
        return "$TAG: pin task=${task.taskId} mode=${task.mode ?: "?"} " +
            "from=[${task.right}x${task.bottom}] " +
            "target=[${target.left},${target.top},${target.right},${target.bottom}] " +
            "exit=${result?.code} out=${out.take(60)} err=${err.take(60)} failed=$failed"
    }
}