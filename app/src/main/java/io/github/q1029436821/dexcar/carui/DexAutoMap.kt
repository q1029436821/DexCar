package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.shizuku.ShizukuTools

/**
 * DeX 连接后的地图可选自动布局（正常版本默认关闭，由用户在设置页选择高德地图/百度地图以及左右位置）。
 *
 * 窗口大小自适应车机屏幕：宽度跟随屏幕可用高度（屏幕高度减去任务栏），也就是“可用高度多少，
 * 窗口宽度就多少”，始终贴满可用高度并保留其余区域给桌面；横屏小宽度时地图最多占 3/4 屏宽，
 * 竖屏时占满屏宽。坐标全部按实际副屏分辨率与任务栏高度实时换算，不写死任何分辨率。
 */
internal object DexAutoMap {
    const val APP_OFF = "off"
    const val APP_AMAP = "amap"
    const val APP_BAIDU = "baidu"
    const val PACKAGE_AMAP = "com.autonavi.minimap"
    const val PACKAGE_BAIDU = "com.baidu.BaiduMap"
    const val SIDE_RIGHT = "right"
    const val SIDE_LEFT = "left"
    private const val TAG = "DEX-AUTO"

    /** 自动地图选项规范化：支持高德地图（amap）、百度地图（baidu），其余一律视为关闭。 */
    fun normalizeApp(value: String?): String = when (value) {
        APP_AMAP, APP_BAIDU -> value
        else -> APP_OFF
    }

    fun packageFor(app: String?): String? = when (normalizeApp(app)) {
        APP_AMAP -> PACKAGE_AMAP
        APP_BAIDU -> PACKAGE_BAIDU
        else -> null
    }

    fun labelFor(app: String?): String = when (normalizeApp(app)) {
        APP_AMAP -> "高德地图"
        APP_BAIDU -> "百度地图"
        else -> "地图"
    }

    data class TargetBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

    data class LaunchResult(val started: Boolean, val notInstalled: Boolean, val detail: String)

    fun normalizeSide(value: String?): String = if (value == SIDE_LEFT) SIDE_LEFT else SIDE_RIGHT

    /** 纯逻辑：按屏幕宽高、任务栏高度与用户选择的一侧，计算地图的目标窗口边界（像素）。 */
    fun targetBounds(
        screenW: Int,
        screenH: Int,
        taskbar: Int,
        side: String = SIDE_RIGHT,
    ): TargetBounds {
        val w = screenW.coerceAtLeast(1)
        val h = screenH.coerceAtLeast(1)
        val safeBar = taskbar.coerceIn(0, (h / 2).coerceAtLeast(0))
        val usableH = (h - safeBar).coerceAtLeast(1)
        // 横屏时地图宽度 = 可用高度（最多 3/4 屏宽，避免挤压小屏桌面）；竖屏时占满屏宽。
        val mapWidth = if (w <= usableH) {
            w
        } else {
            val maxByWidth = (w * 3 / 4).coerceAtLeast(1)
            usableH.coerceAtMost(maxByWidth).coerceAtMost(w)
        }
        val leftSide = normalizeSide(side) == SIDE_LEFT
        val targetLeft = if (leftSide) 0 else (w - mapWidth).coerceAtLeast(0)
        val targetRight = if (leftSide) mapWidth.coerceAtMost(w) else w
        return TargetBounds(left = targetLeft, top = 0, right = targetRight, bottom = usableH)
    }

    /** 当前 freeform 任务是否已经落在目标区域（允许系统几像素取整误差）。 */
    fun matches(task: DexWindowControl.DeckTask, target: TargetBounds, tolerance: Int = 8): Boolean =
        task.left in (target.left - tolerance)..(target.left + tolerance) &&
            task.top in (target.top - tolerance)..(target.top + tolerance) &&
            task.right in (target.right - tolerance)..(target.right + tolerance) &&
            task.bottom in (target.bottom - tolerance)..(target.bottom + tolerance)

    fun isResizableMode(mode: String?): Boolean =
        mode == null || mode == "freeform" || mode == "multi-window"

    /** 在副屏冷启动所选地图，显式使用 freeform，保证后续 `am task resize` 可生效。 */
    suspend fun launch(displayId: Int, packageName: String = PACKAGE_BAIDU): LaunchResult {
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
     * 把地图任务固定到目标区域。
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
            "from=[${task.left},${task.top},${task.right},${task.bottom}] " +
            "target=[${target.left},${target.top},${target.right},${target.bottom}] " +
            "exit=${result?.code} out=${out.take(60)} err=${err.take(60)} failed=$failed"
    }
}
