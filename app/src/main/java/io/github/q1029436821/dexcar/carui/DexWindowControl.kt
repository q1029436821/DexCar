package io.github.q1029436821.dexcar.carui

import android.content.Context
import io.github.q1029436821.dexcar.shizuku.ShizukuTools

/**
 * DeX 副屏窗口控制。
 *
 * One UI 8 / Android 16 的 `am start` 已经移除了 `--bounds`，因此窗口边界必须在
 * 启动后用 `am task resize` 设置。这里统一解析 `dumpsys activity activities` 的
 * display 段，确保只操作车机副屏上的任务，绝不误改手机主屏任务。
 */
internal object DexWindowControl {
    data class TopTask(
        val packageName: String?,
        val taskId: Int?,
        val activity: String?,
    )

    private val taskPattern = Regex("""\* Task\{[^}]*#(\d+)""")
    private val topPackagePatterns = listOf(
        Regex("""topResumedActivity=ActivityRecord\{[^}]*?\s([A-Za-z0-9_.]+)/"""),
        Regex("""mResumedActivity:\s*ActivityRecord\{[^}]*?\s([A-Za-z0-9_.]+)/"""),
        Regex("""mFocusedApp=.*?\s([A-Za-z0-9_.]+)/"""),
    )
    private val topActivityPattern = Regex("""topResumedActivity=ActivityRecord\{([^}]*)\}""")

    suspend fun topTask(displayId: Int): TopTask {
        val dump = runCatching {
            ShizukuTools.exec("dumpsys activity activities", 8_000).out
        }.getOrDefault("")
        val section = displaySection(dump, displayId)
        if (section.isBlank()) return TopTask(null, null, null)

        val topIndex = section.indexOf("topResumedActivity=")
        val beforeTop = if (topIndex >= 0) section.substring(0, topIndex) else section
        val taskId = taskPattern.findAll(beforeTop).lastOrNull()
            ?.groupValues?.get(1)?.toIntOrNull()
        val packageName = topPackagePatterns.firstNotNullOfOrNull { regex ->
            regex.find(section)?.groupValues?.get(1)
        }
        val activity = topActivityPattern.find(section)?.groupValues?.get(1)?.trim()
        return TopTask(packageName, taskId, activity)
    }

    data class DeckTask(
        val taskId: Int,
        val packageName: String,
        val right: Int,
        val bottom: Int,
        /** 任务顶层 Activity 的类名（例如 SecondaryLauncher / RecentsActivity），用于区分同名 Launcher 任务。 */
        val activity: String? = null,
    )

    private val stackTaskPattern = Regex(
        """taskId=(\d+):\s*([A-Za-z0-9_.]+)/.*?bounds=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""",
    )
    private val stackTopActivityPattern = Regex(
        """topActivity=ComponentInfo\{([^/}]+)/([^}]+)\}""",
    )
    private val stackTaskActivityPattern = Regex(
        """taskId=\d+:\s*[^/\s]+/([^\s]+)""",
    )

    const val LAUNCHER_PACKAGE = "com.sec.android.app.launcher"

    /** 三星多任务中心（RecentsActivity）与桌面同属 launcher 包，但属于独立任务。 */
    fun isRecentsTask(task: DeckTask?): Boolean =
        task?.packageName == LAUNCHER_PACKAGE &&
            task.activity?.contains("RecentsActivity", ignoreCase = true) == true

    fun isLauncherHome(task: DeckTask?): Boolean =
        task?.packageName == LAUNCHER_PACKAGE && !isRecentsTask(task)

    internal fun activityOf(taskLine: String): String? {
        stackTopActivityPattern.find(taskLine)?.groupValues?.get(2)?.trim()?.takeIf { it.isNotEmpty() }
            ?.let { return it }
        return stackTaskActivityPattern.find(taskLine)?.groupValues?.get(1)?.trim()
            ?.substringBefore('{')?.takeIf { it.isNotEmpty() }
    }

    /** 用 `am stack list`（输出很小）读副屏最上层任务，含 taskId 和真实 bounds。 */
    suspend fun topTaskFast(displayId: Int): DeckTask? {
        val out = runCatching { ShizukuTools.exec("am stack list", 4_000).out }.getOrNull()
            ?: return null
        return parseTopTask(out, displayId)
    }

    /**
     * `am stack list` 中同一 displayId 可能出现多个 RootTask：顶部可见任务在前，
     * 桌面/被覆盖任务在后且 `visible=false`。必须优先返回第一个 visible=true 的任务；
     * 只取“该 display 的第一行任务”在部分 DeX 布局下会把后台 launcher 当成最上层。
     */
    internal fun parseTopTask(out: String, displayId: Int): DeckTask? {
        var currentDisplay = -1
        var fallback: DeckTask? = null
        for (raw in out.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("RootTask ")) {
                currentDisplay = Regex("""displayId=(\d+)""").find(line)
                    ?.groupValues?.get(1)?.toIntOrNull() ?: -1
                continue
            }
            if (currentDisplay != displayId) continue
            val m = stackTaskPattern.find(line) ?: continue
            val task = DeckTask(
                taskId = m.groupValues[1].toInt(),
                packageName = m.groupValues[2],
                right = m.groupValues[5].toInt(),
                bottom = m.groupValues[6].toInt(),
                activity = activityOf(line),
            )
            if (line.contains("visible=true")) return task
            if (fallback == null) fallback = task
        }
        return fallback
    }

    internal fun parseTopPackage(out: String, displayId: Int): String? =
        parseTopTask(out, displayId)?.packageName

    /** 屏幕宽高 + 任务栏高度，进会话时取一次即可（DPI/分辨率固定）。 */
    suspend fun geometry(context: Context, displayId: Int): Triple<Int, Int, Int>? {
        val (w, h) = displaySize(displayId) ?: return null
        val bar = taskbarHeight(context, displayId)
        if (bar <= 0 || h <= bar * 2) return null
        return Triple(w, h, bar)
    }

    /**
     * 让窗口占「满屏宽 × (屏幕高 - 任务栏高)」。
     *
     * 三星 DeX 标题栏的放大/还原是系统自带功能（点一下满屏、再点一下还原），
     * 不能每轮都强制 resize，否则还原会被顶回去。规则：
     * - 用户点放大 → 系统放到整屏高（会压住任务栏）→ 这里立刻收敛到任务栏之上
     * - 用户点还原 → 窗口变小 → 完全不动，尊重系统的还原尺寸
     * - 新开的窗口只占一部分（DeX 默认）→ 开窗后 2 秒内拉到位一次，之后不再干预
     */
    suspend fun fitTask(task: DeckTask, w: Int, h: Int, bar: Int, allowGrow: Boolean): String? {
        val targetH = (h - bar).coerceAtLeast(h / 2)
        if (task.right >= w - 8 && kotlin.math.abs(task.bottom - targetH) <= 8) return null
        val maximized = task.bottom >= h - 6
        if (!maximized && !allowGrow) return null
        val out = runCatching {
            ShizukuTools.exec("am task resize ${task.taskId} 0 0 $w $targetH", 4_000).out
        }.getOrNull()
        val tag = if (maximized) "最大化收敛" else "铺满调整"
        return "$tag task=${task.taskId} from=[${task.right}x${task.bottom}] target=[${w}x$targetH] bar=$bar out=${out?.take(30)}"
    }

    /**
     * 探测 DeX 任务栏高度（px）。优先从窗口 dump 里找三星 launcher 的 Taskbar 窗口，
     * 找不到时退回 56dp。全屏应用要按「屏幕高度 - 任务栏高度」摆放，避免被压住。
     */
    suspend fun taskbarHeight(context: Context, displayId: Int): Int {
        val size = displaySize(displayId) ?: return 64
        val (screenW, screenH) = size
        // 以副屏实际 DPI 换算 56dp（DeX 任务栏标准高度）。App resources 用的是主屏密度，
        // 不能直接拿来乘；必须读 `wm density -d <id>` 的 Override/Physical density。
        val densityOut = runCatching {
            ShizukuTools.exec("wm density -d $displayId", 4_000).out
        }.getOrDefault("")
        val dpi = Regex("""Override density:\s*(\d+)""").find(densityOut)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""Physical density:\s*(\d+)""").find(densityOut)?.groupValues?.get(1)?.toIntOrNull()
        val estimate = if (dpi != null && dpi > 0) {
            ((56L * dpi) / 160L).toInt().coerceIn(40, 180)
        } else {
            // 读不到 DPI 时按副屏高度比例兜底，1280x720 约 63px。
            (screenH * 0.09f).toInt().coerceIn(48, 140)
        }
        val dump = runCatching {
            ShizukuTools.exec("dumpsys window windows", 8_000).out
        }.getOrDefault("")
        if (dump.isBlank()) return estimate
        return parseTaskbarHeight(dump, screenW, screenH, estimate) ?: estimate
    }

    /**
     * 从 `dumpsys window windows` 里挑任务栏高度。只在窗口高度与 56dp 估算值量级相符时
     * 才采信；否则 180px 之类的扩展区域窗口会把应用压成 540px 高，导致画面比例全错。
     */
    internal fun parseTaskbarHeight(
        dump: String,
        screenW: Int,
        screenH: Int,
        estimate: Int,
    ): Int? {
        val framePattern = Regex("""(?:mFrame|frame)=\[(\d+),(\d+)\]\[(\d+),(\d+)\]""")
        var best: Int? = null
        dump.lineSequence().forEach { line ->
            val frame = framePattern.find(line) ?: return@forEach
            val left = frame.groupValues[1].toIntOrNull() ?: return@forEach
            val top = frame.groupValues[2].toIntOrNull() ?: return@forEach
            val right = frame.groupValues[3].toIntOrNull() ?: return@forEach
            val bottom = frame.groupValues[4].toIntOrNull() ?: return@forEach
            val h = bottom - top
            val w = right - left
            if (h !in 24..200) return@forEach
            val fullWidth = w >= screenW * 0.8f
            val atBottom = bottom >= screenH - 8 && top >= screenH * 0.8f
            val named = line.contains("Taskbar", ignoreCase = true) ||
                line.contains("task_bar", ignoreCase = true)
            val plausible = h >= (estimate * 0.55f).toInt() && h <= (estimate * 1.55f).toInt()
            if (plausible && ((fullWidth && atBottom) || named)) {
                best = maxOf(best ?: 0, h)
            }
        }
        return best
    }

    /** 当前副屏的物理宽高；用于把自绘桌面铺满车机屏，而不是固定写死 720P。 */
    suspend fun displaySize(displayId: Int): Pair<Int, Int>? = runCatching {
        val out = ShizukuTools.exec("wm size -d $displayId", 4_000).out
        // Samsung DeX 可能给副屏加 Override size。Override 才是实际逻辑分辨率，
        // 直接按 Physical 铺满会只占左上角。
        val match = Regex("""Override size: (\d+)x(\d+)""").find(out)
            ?: Regex("""Physical size: (\d+)x(\d+)""").find(out)
            ?: return@runCatching null
        val w = match.groupValues[1].toIntOrNull() ?: return@runCatching null
        val h = match.groupValues[2].toIntOrNull() ?: return@runCatching null
        if (w in 320..7680 && h in 240..4320) w to h else null
    }.getOrNull()

    /**
     * 找出副屏上属于某个包的任务（不要求它在最前）。同一个应用重复点开时用它把已有
     * 任务拉到前台，而不是再建一个新任务。
     */
    suspend fun findTask(displayId: Int, packageName: String): Int? {
        val dump = runCatching {
            ShizukuTools.exec("dumpsys activity activities", 8_000).out
        }.getOrDefault("")
        val section = displaySection(dump, displayId)
        if (section.isBlank()) return null
        var taskId: Int? = null
        for (line in section.lineSequence()) {
            taskPattern.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { taskId = it }
            val id = taskId ?: continue
            if (line.contains(packageName)) return id
        }
        return null
    }

    /**
     * 用 `am stack list`（输出小、不触发整份 activity dump）判断副屏最上层是哪个包。
     * DeX 桌面本体就是三星桌面的 SecondaryLauncher，用它判断“桌面是否在前”。
     */
    suspend fun topPackage(displayId: Int): String? {
        val out = runCatching { ShizukuTools.exec("am stack list", 4_000).out }.getOrNull()
            ?: return null
        return parseTopPackage(out, displayId)
    }

    /** 把已有任务拉到前台；失败时返回 false，由调用方退回普通启动。 */
    suspend fun focusTask(taskId: Int): Boolean = runCatching {
        ShizukuTools.exec("am task focus $taskId", 4_000).ok
    }.getOrDefault(false)

    /** 直接把副屏最上层任务 resize 到指定区域；用于自绘桌面铺满整屏。 */
    suspend fun resizeTop(displayId: Int, bounds: String): String {
        val top = topTask(displayId)
        val taskId = top.taskId ?: return "no task on display=$displayId"
        val rect = bounds.split(",").mapNotNull { it.trim().toIntOrNull() }
        if (rect.size != 4) return "bad bounds $bounds"
        val result = runCatching {
            ShizukuTools.exec(
                "am task resize $taskId ${rect[0]} ${rect[1]} ${rect[2]} ${rect[3]}",
                6_000,
            )
        }.getOrNull()
        return "task=$taskId top=${top.packageName} exit=${result?.code} err=${result?.err?.take(120)}"
    }

    suspend fun resizeTopIfPackage(displayId: Int, packageName: String, bounds: String): String {
        val top = topTask(displayId)
        if (top.packageName != packageName) {
            return "skip top=${top.packageName} (expected $packageName)"
        }
        val taskId = top.taskId ?: return "no task for $packageName"
        val rect = bounds.split(",").mapNotNull { it.trim().toIntOrNull() }
        if (rect.size != 4) return "bad bounds $bounds"
        val result = runCatching {
            ShizukuTools.exec(
                "am task resize $taskId ${rect[0]} ${rect[1]} ${rect[2]} ${rect[3]}",
                6_000,
            )
        }.getOrNull()
        return "task=$taskId exit=${result?.code} err=${result?.err?.take(120)}"
    }

    suspend fun closeForeground(context: Context, displayId: Int): String {
        val top = topTask(displayId)
        val packageName = top.packageName ?: return "no foreground on display=$displayId"
        if (packageName == context.packageName) return "skip self"
        if (packageName == "com.sec.android.app.launcher" ||
            packageName.contains("honeyspace") ||
            packageName.contains("desktoplauncher")
        ) {
            return "skip home=$packageName"
        }
        val result = runCatching {
            ShizukuTools.exec("am force-stop $packageName", 6_000)
        }.getOrNull()
        return "pkg=$packageName task=${top.taskId} exit=${result?.code} " +
            "err=${result?.err?.take(120)}"
    }

    private fun displaySection(dump: String, displayId: Int): String {
        val marker = "Display #$displayId "
        val start = dump.indexOf(marker)
        if (start < 0) return ""
        val next = dump.indexOf("\nDisplay #", start + marker.length)
        return if (next < 0) dump.substring(start) else dump.substring(start, next)
    }
}
