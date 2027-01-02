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
    /**
     * Android 16 / One UI 8 上 `am stack list` 会直接返回
     * `Failure calling service activity: Failed transaction`，不能再用它判断任务栈。
     * `dumpsys activity activities` 全量约 100KB，这里用 grep 只保留 Display 段、
     * Task 头、顶层 Activity 与 taskBounds 行（输出仅几 KB），兼作轻量轮询。
     */
    internal const val TASK_DUMP_COMMAND =
        "timeout 2 dumpsys activity activities | grep -E '^Display #|\\* Task\\{|\\* Hist|topResumedActivity=|mResumedActivity:|^ *mBounds=Rect|taskBounds=Rect|^ *CurrentConfiguration=\\{|^ActivityTaskSupervisor state:|displayChangedWithoutRestart=|fixedRotationTransformState=|fixedRotationConfig='"

    internal const val WINDOW_LIST_COMMAND =
        "timeout 2 dumpsys window windows | grep -E 'Window #|mDisplayId=|isVisible=|mOwnerUid=|ty='"

    /** 读取副屏顶层覆盖窗口状态；只查询目标 display，避免把手机主屏通知栏算进来。 */
    suspend fun overlayState(displayId: Int): ProjectedActivityDiagnostics.OverlayState {
        // 窗口列表读取失败/超时必须显式失败，让调用方保留上一次状态；
        // 若谎报空状态，通知面板/多任务中心会被误判已关闭，底部触摸又退回桌面鼠标模式。
        val r = runCatching { ShizukuTools.exec(WINDOW_LIST_COMMAND, 2_500) }.getOrNull()
        if (r == null || !r.ok || r.out.isBlank()) error("window list unavailable")
        return ProjectedActivityDiagnostics.overlayState(r.out, displayId)
    }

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
        // 优先使用过滤后的轻量解析（与 watchDexDesktop 一致）；仅当它未拿到任务时才回退完整 dump。
        val fastOut = runCatching { ShizukuTools.exec(TASK_DUMP_COMMAND, 4_000).out }.getOrNull().orEmpty()
        parseTopTaskFromActivities(fastOut, displayId)?.let { task ->
            return TopTask(task.packageName.ifEmpty { null }, task.taskId, task.activity)
        }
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
        /** 任务窗口模式（fullscreen / freeform / multi-window）；fullscreen 由系统任务栏 inset 处理，不能 task resize。 */
        val mode: String? = null,
        /** 任务内 Activity 当前生效的配置密度（dpi），来自 dumpsys 的 CurrentConfiguration。 */
        val densityDpi: Int? = null,
        /** 任务窗口左上角；与 right/bottom 一起用于判断自由窗口是否真的落在目标区域。 */
        val left: Int = 0,
        val top: Int = 0,
        /** dumpsys 任务类型：standard / home / recents / undefined（容器）。 */
        val taskType: String? = null,
        /** 顶层 Activity 被系统标记为“换到另一个显示屏但没有重建”，旧屏资源/布局可能仍留在进程里。 */
        val displayChangedWithoutRestart: Boolean = false,
        /** 顶层 Activity 的固定旋转配置密度（fixedRotationConfig），旧手机竖屏通常固定为 600dpi。 */
        val fixedRotationTransformDpi: Int? = null,
        /** fixedRotationConfig 里的 mBounds 宽高；比副屏还大说明它还是手机主屏（1440×3120）的固定配置。 */
        val fixedRotationWidth: Int = 0,
        val fixedRotationHeight: Int = 0,
    )

    /**
     * 一次任务 dump 解析出的窗口快照：顶层任务 + 该副屏上所有可见自由窗口（按 Z 序）。
     * 顶层用于决定桌面/应用模式与自绘标题栏；自由窗口列表用于壁纸合成器按并集抠黑，
     * 不能只抠顶层一个矩形，否则下层仍可见的第二个应用会被整窗抠透明。
     */
    data class TaskSnapshot(
        val top: DeckTask? = null,
        val visibleFreeforms: List<DeckTask> = emptyList(),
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

    private val dumpDisplayHeader = Regex("""^\s*Display #(\d+)\b""")
    private val dumpTaskPattern = Regex("""^\s*\*\s*Task\{[^}]*#(\d+)\b""")
    private val dumpTaskVisible = Regex("""\bvisible=(true|false)\b""")
    private val dumpTaskIntent = Regex("""\bI=([A-Za-z0-9_.]+)/([^\s}]+)""")
    private val dumpTaskApp = Regex("""\bA=\d+:([A-Za-z0-9_.]+)\b""")
    private val dumpTaskMode = Regex("""\bmode=(\w+)\b""")
    private val dumpTaskTypePattern = Regex("""\btype=(\w+)\b""")
    private val dumpResumedActivity = Regex(
        """(?:topResumedActivity=|mResumedActivity:)\s*ActivityRecord\{[^}]*?\s([A-Za-z0-9_.$]+)/([^\s}]+)""",
    )
    private val dumpTaskBounds = Regex(
        """taskBounds=Rect\((-?\d+),\s*(-?\d+)\s*-\s*(-?\d+),\s*(-?\d+)\)""",
    )
    private val dumpTaskMBounds = Regex(
        """^\s*mBounds=Rect\((-?\d+),\s*(-?\d+)\s*-\s*(-?\d+),\s*(-?\d+)\)""",
    )
    private val dumpTaskDensity = Regex(
        """CurrentConfiguration=\{.*?(\d+)dpi\b""",
    )
    private val dumpHistPattern = Regex("""^\s*\*\s*Hist\b""")
    private val dumpDisplayChangedWithoutRestart = Regex("""\bdisplayChangedWithoutRestart=true\b""")
    private val dumpFixedRotationConfigDpi = Regex("""fixedRotationConfig=\{[^\n]*?(\d+)dpi\b""")
    private val dumpFixedRotationConfigBounds = Regex(
        """fixedRotationConfig=\{[^\n]*?mBounds=Rect\((-?\d+),\s*(-?\d+)\s*-\s*(-?\d+),\s*(-?\d+)\)""",
    )

    /**
     * 解析 `dumpsys activity activities`（经 [TASK_DUMP_COMMAND] 过滤后的精简输出）。
     * 同一 display 下可能存在多个任务，按 Display 段内顺序返回第一个 visible=true 的任务，
     * 并带上顶层 Resumed Activity 与 taskBounds，兼容 Android 16 三星真机格式。
     */
    internal fun parseTopTaskFromActivities(out: String, displayId: Int): DeckTask? =
        parseTaskSnapshotFromActivities(out, displayId).top

    /**
     * 单次解析目标副屏的顶层任务与全部可见自由窗口。除顶层外，Samsung DeX 多窗口下
     * 其它仍显示在屏幕上的自由窗口也会标成 visible=true；壁纸合成器需要它们的完整矩形。
     */
    internal fun parseTaskSnapshotFromActivities(out: String, displayId: Int): TaskSnapshot {
        class Builder(
            val taskId: Int,
            var packageName: String,
            var activity: String?,
            val visible: Boolean,
            val mode: String?,
            val taskType: String?,
        ) {
            var left: Int = 0
            var right: Int = 0
            var top: Int = 0
            var bottom: Int = 0
            var hasMBounds: Boolean = false
            var densityDpi: Int? = null
            var displayChangedWithoutRestart: Boolean = false
            var fixedRotationTransformDpi: Int? = null
            var fixedRotationWidth: Int = 0
            var fixedRotationHeight: Int = 0
            /** 0=还没遇到 Hist 行（兼容精简/单测 dump），1=顶层 ActivityRecord，2=后面的历史 Activity。 */
            var histPhase: Int = 0
            fun isTopActivityRecord() = histPhase != 2
            fun build() = DeckTask(
                taskId, packageName, right, bottom, activity, mode, densityDpi, left, top, taskType,
                displayChangedWithoutRestart, fixedRotationTransformDpi, fixedRotationWidth, fixedRotationHeight,
            )
        }

        var display = -1
        var current: Builder? = null
        var visibleRecents: DeckTask? = null
        var visibleApp: DeckTask? = null
        var visibleLauncher: DeckTask? = null
        var fallback: DeckTask? = null
        val visibleFreeforms = mutableListOf<DeckTask>()
        fun flush() {
            val b = current ?: return
            current = null
            if (b.packageName.isEmpty()) return
            val task = b.build()
            if (fallback == null) fallback = task
            if (!b.visible) return
            // 部分布局（旧虚拟屏/多窗口）会把 launcher Home 任务排在可见应用任务前面，
            // 只取“第一个 visible”会把前台音乐/视频误判成桌面：导致触摸走桌面鼠标模式、
            // 通知栏媒体键被当成鼠标点击（暂停变切歌）、fitTask/关闭前台全部失效。
            // 优先级：可见 Recents（覆盖层）> 可见普通应用 > 可见 launcher Home。
            if (task.packageName == LAUNCHER_PACKAGE) {
                if (isRecentsTask(task)) {
                    if (visibleRecents == null) visibleRecents = task
                } else if (visibleLauncher == null) {
                    visibleLauncher = task
                }
            } else {
                if (visibleApp == null) visibleApp = task
                val container = task.taskType == "undefined" || task.taskType == "home" || task.taskType == "recents"
                if (!container && task.mode == "freeform" &&
                    task.right > task.left && task.bottom > task.top &&
                    task.packageName != SELF_PACKAGE &&
                    visibleFreeforms.none { it.taskId == task.taskId }) {
                    visibleFreeforms += task
                }
            }
        }
        for (raw in out.lineSequence()) {
            if (raw.trim() == "ActivityTaskSupervisor state:") break
            val header = dumpDisplayHeader.find(raw)
            if (header != null) {
                flush()
                display = header.groupValues[1].toIntOrNull() ?: -1
                continue
            }
            if (display != displayId) continue
            val taskMatch = dumpTaskPattern.find(raw)
            if (taskMatch != null) {
                flush()
                val id = taskMatch.groupValues[1].toIntOrNull() ?: continue
                val intent = dumpTaskIntent.find(raw)
                val pkg = intent?.groupValues?.get(1)
                    ?: dumpTaskApp.find(raw)?.groupValues?.get(1)
                    ?: ""
                val visible = dumpTaskVisible.find(raw)?.groupValues?.get(1) != "false"
                val mode = dumpTaskMode.find(raw)?.groupValues?.get(1)
                val type = dumpTaskTypePattern.find(raw)?.groupValues?.get(1)
                current = Builder(id, pkg, intent?.groupValues?.get(2), visible, mode, type)
                continue
            }
            val builder = current ?: continue
            if (dumpHistPattern.containsMatchIn(raw)) {
                builder.histPhase = if (builder.histPhase == 0) 1 else 2
                continue
            }
            // 只看任务顶层 ActivityRecord：历史 Activity 里的旧屏配置不能算到当前任务头上。
            if (!builder.isTopActivityRecord()) continue
            if (builder.densityDpi == null) {
                dumpTaskDensity.find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let { builder.densityDpi = it }
            }
            if (dumpDisplayChangedWithoutRestart.containsMatchIn(raw)) {
                builder.displayChangedWithoutRestart = true
            }
            if (builder.fixedRotationTransformDpi == null) {
                dumpFixedRotationConfigDpi.find(raw)?.groupValues?.get(1)?.toIntOrNull()?.let {
                    builder.fixedRotationTransformDpi = it
                }
            }
            if (builder.fixedRotationWidth <= 0) {
                dumpFixedRotationConfigBounds.find(raw)?.let { match ->
                    val l = match.groupValues[1].toIntOrNull() ?: 0
                    val t = match.groupValues[2].toIntOrNull() ?: 0
                    val r = match.groupValues[3].toIntOrNull() ?: 0
                    val b = match.groupValues[4].toIntOrNull() ?: 0
                    builder.fixedRotationWidth = (r - l).coerceAtLeast(0)
                    builder.fixedRotationHeight = (b - t).coerceAtLeast(0)
                }
            }
            dumpResumedActivity.find(raw)?.let { match ->
                builder.packageName = match.groupValues[1]
                builder.activity = match.groupValues[2]
            }
            // 优先 Task 当前 mBounds：`am task resize` 后 mLastReportedActivityWindowInfo 的
            // taskBounds 会短暂（甚至锁屏时长期）保留旧值，只看它会导致重复 resize 死循环。
            if (!builder.hasMBounds) {
                dumpTaskMBounds.find(raw)?.let { match ->
                    match.groupValues[1].toIntOrNull()?.let { builder.left = it }
                    match.groupValues[2].toIntOrNull()?.let { builder.top = it }
                    match.groupValues[3].toIntOrNull()?.let { builder.right = it }
                    match.groupValues[4].toIntOrNull()?.let { builder.bottom = it }
                    builder.hasMBounds = true
                }
            }
            if (!builder.hasMBounds && builder.right == 0 && builder.bottom == 0) {
                dumpTaskBounds.find(raw)?.let { match ->
                    builder.left = match.groupValues[1].toIntOrNull() ?: builder.left
                    builder.top = match.groupValues[2].toIntOrNull() ?: builder.top
                    builder.right = match.groupValues[3].toIntOrNull() ?: builder.right
                    builder.bottom = match.groupValues[4].toIntOrNull() ?: builder.bottom
                }
            }
        }
        flush()
        val top = visibleRecents ?: visibleApp ?: visibleLauncher ?: fallback
        val topIsAppFreeform = top != null &&
            top.packageName != LAUNCHER_PACKAGE &&
            top.packageName != SELF_PACKAGE &&
            top.mode == "freeform" &&
            top.right > top.left && top.bottom > top.top &&
            top.taskType != "undefined" && top.taskType != "home" && top.taskType != "recents"
        val freeforms = if (topIsAppFreeform) {
            listOf(top) + visibleFreeforms.filter { it.taskId != top!!.taskId }
        } else {
            visibleFreeforms
        }
        return TaskSnapshot(top, freeforms)
    }

    private const val SELF_PACKAGE = "io.github.q1029436821.dexcar"
    private val recentTaskTypePattern = Regex("""\btype=(\w+)""")

    /**
     * 从过滤后的 `dumpsys activity activities` 中列出目标副屏上的应用任务（最近使用/运行中），
     * 顺序与系统一致：顶层在前。只保留应用叶子任务：
     * - 跳过 Organizer 容器（type=undefined / home / recents）以及 launcher 桌面、本应用面板；
     * - 同一包多任务时保留最靠前的一个，避免同一应用重复占多张卡片；
     * - 不要求 visible=true，因为除当前顶层外的应用都会被系统标成 invisible。
     */
    internal fun parseRecentTasks(
        out: String,
        displayId: Int,
        excludePackages: Set<String> = setOf(SELF_PACKAGE),
    ): List<DeckTask> {
        class Builder(
            val taskId: Int,
            var packageName: String,
            var activity: String?,
            val visible: Boolean,
            val mode: String?,
            val type: String?,
        ) {
            fun build() = DeckTask(taskId, packageName, 0, 0, activity, mode, null, 0, 0)
        }

        var display = -1
        var current: Builder? = null
        val tasks = ArrayList<DeckTask>()
        val seenPackages = HashSet<String>()
        fun flush() {
            val b = current ?: return
            current = null
            if (display != displayId) return
            val rawPkg = b.packageName.trim()
            // 系统设置等任务在 Task 头里显示为 `com.android.settings.root`（root task 容器），
            // 直接拿去查图标/名称会落到默认字母图标 + “root”；剥掉 .root 才是真实应用包。
            val pkg = rawPkg.removeSuffix(".root").ifEmpty { rawPkg }
            if (pkg.isEmpty() || pkg == LAUNCHER_PACKAGE || pkg in excludePackages) return
            if (pkg == "android" || pkg.startsWith("com.android.systemui")) return
            val type = b.type
            if (type == "home" || type == "recents" || type == "undefined") return
            if (!seenPackages.add(pkg)) return
            b.packageName = pkg
            tasks += b.build()
        }
        for (raw in out.lineSequence()) {
            if (raw.trim() == "ActivityTaskSupervisor state:") break
            val header = dumpDisplayHeader.find(raw)
            if (header != null) {
                flush()
                display = header.groupValues[1].toIntOrNull() ?: -1
                continue
            }
            if (display != displayId) continue
            val taskMatch = dumpTaskPattern.find(raw)
            if (taskMatch != null) {
                flush()
                val id = taskMatch.groupValues[1].toIntOrNull() ?: continue
                val intent = dumpTaskIntent.find(raw)
                val pkg = intent?.groupValues?.get(1)
                    ?: dumpTaskApp.find(raw)?.groupValues?.get(1)
                    ?: ""
                val visible = dumpTaskVisible.find(raw)?.groupValues?.get(1) != "false"
                val mode = dumpTaskMode.find(raw)?.groupValues?.get(1)
                val type = recentTaskTypePattern.find(raw)?.groupValues?.get(1)
                current = Builder(
                    taskId = id,
                    packageName = pkg,
                    activity = intent?.groupValues?.get(2),
                    visible = visible,
                    mode = mode,
                    type = type,
                )
                continue
            }
            val builder = current ?: continue
            dumpResumedActivity.find(raw)?.let { match ->
                builder.packageName = match.groupValues[1]
                builder.activity = match.groupValues[2].trim()
            }
        }
        flush()
        return tasks
    }

    /**
     * 列出副屏上的应用任务。优先用轻量过滤 dump；只有过滤输出里没有该 Display 段
     * （命令失败/被截断）才回退一次完整 dump，避免每次都读 ~100KB。
     */
    suspend fun recentTasks(
        displayId: Int,
        excludePackages: Set<String> = setOf(SELF_PACKAGE),
    ): List<DeckTask> {
        val filtered = runCatching { ShizukuTools.exec(TASK_DUMP_COMMAND, 4_000).out }.getOrNull().orEmpty()
        val hasDisplay = Regex("""(?m)^\s*Display #$displayId\b""").containsMatchIn(filtered)
        if (hasDisplay) return parseRecentTasks(filtered, displayId, excludePackages)
        if (filtered.isNotBlank()) return emptyList()
        val full = runCatching { ShizukuTools.exec("dumpsys activity activities", 8_000).out }
            .getOrDefault("")
        return parseRecentTasks(full, displayId, excludePackages)
    }

    /**
     * 从过滤后的 activity dump 里找目标副屏的 launcher Home 任务 id。
     * 三星副屏桌面通常是 `type=home` 的 SecondaryLauncher 任务；RecentsActivity 属于同包但必须排除。
     */
    internal fun parseLauncherHomeTaskId(out: String, displayId: Int): Int {
        var display = -1
        var candidate = -1
        var isHome = false
        var found = -1
        fun flush() {
            if (display == displayId && isHome && candidate > 0) found = candidate
        }
        for (raw in out.lineSequence()) {
            if (raw.trim() == "ActivityTaskSupervisor state:") break
            val header = dumpDisplayHeader.find(raw)
            if (header != null) {
                flush()
                display = header.groupValues[1].toIntOrNull() ?: -1
                candidate = -1
                isHome = false
                continue
            }
            if (display != displayId) continue
            val task = dumpTaskPattern.find(raw)
            if (task != null) {
                flush()
                candidate = task.groupValues[1].toIntOrNull() ?: -1
                isHome = raw.contains("type=home") ||
                    (raw.contains("com.sec.android.app.launcher") &&
                        !raw.contains("RecentsActivity", ignoreCase = true))
                continue
            }
            if (candidate <= 0) continue
            if (raw.contains("RecentsActivity", ignoreCase = true)) {
                isHome = false
            } else if (raw.contains("SecondaryLauncher")) {
                isHome = true
            }
        }
        flush()
        return found
    }

    /** 读取目标副屏的 launcher Home 任务 id；读取/解析失败返回 -1。 */
    suspend fun launcherHomeTaskId(displayId: Int): Int {
        val out = runCatching { ShizukuTools.exec(TASK_DUMP_COMMAND, 4_000).out }.getOrNull()
            ?: return -1
        return parseLauncherHomeTaskId(out, displayId)
    }

    /** 由包名 + 顶层 Activity 拼出 `am start -n` 可用的 component。 */
    internal fun taskComponent(task: DeckTask): String? {
        val pkg = task.packageName.trim().ifEmpty { return null }
        val raw = task.activity?.substringBefore('{')?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val cls = when {
            raw.startsWith("$pkg.") -> raw
            raw.startsWith(".") -> pkg + raw
            raw.contains(".") -> raw
            else -> "$pkg.$raw"
        }
        return "$pkg/$cls"
    }

    /** 轻量判定 am 命令是否实际失败了；`am` 许多错误仍返回 exit=0，不能只看 exit code。 */
    internal fun commandFailed(code: Int, out: String, err: String): Boolean {
        if (code != 0) return true
        val text = (out + "\n" + err).lowercase()
        return "unknown command" in text || "error:" in text || "exception" in text ||
            "failure calling service" in text || "does not exist" in text ||
            "no activities found" in text
    }

    /** 解析 `cmd package resolve-activity --brief` 输出中的 `pkg/component` 行。 */
    internal fun parseResolveActivityComponent(out: String, packageName: String): String? {
        val expectedPrefix = "$packageName/"
        return out.lineSequence()
            .map { it.trim() }
            .lastOrNull { line ->
                line.startsWith(expectedPrefix) && '/' in line && ' ' !in line &&
                    !line.contains("Exception", ignoreCase = true)
            }
    }

    /** 后台任务在过滤 dump 里常常没有 topResumedActivity；兜底时查一下桌面入口组件。 */
    private suspend fun resolveLauncherComponent(packageName: String): String? {
        val pkg = packageName.trim()
        if (pkg.isEmpty()) return null
        val r = runCatching {
            ShizukuTools.exec(
                "cmd package resolve-activity --brief -a android.intent.action.MAIN " +
                    "-c android.intent.category.LAUNCHER ${io.github.q1029436821.dexcar.shizuku.shellQuote(pkg)}",
                3_000,
            )
        }.getOrNull() ?: return null
        if (commandFailed(r.code, r.out, r.err)) return null
        return parseResolveActivityComponent(r.out, pkg)
    }

    /**
     * 切换回指定任务：按 `am task focus` → `am task move-to-front` → 按原 Activity
     * `am start --display ... --windowingMode 5 -f REORDER_TO_FRONT` 逐级兜底。
     * 必须显式指定自由窗口：`am start` 在副屏上对部分应用（网易云音乐、抖音、QQ、汽水音乐等）
     * 会落回 fullscreen，尤其是旧任务记录为全屏时；显式 mode 5 才能稳定以自由窗口打开并带标题栏。
     * 后台任务没有 topResumedActivity 时再解析桌面入口组件重试；每步都回读顶层任务校验。
     * 返回执行结果摘要（写日志用），成功时以 via=... 开头。
     */
    internal fun reorderStartCommand(displayId: Int, component: String): String =
        "am start --display $displayId --user 0 --windowingMode 5 " +
            "-n ${io.github.q1029436821.dexcar.shizuku.shellQuote(component)} -f 0x00020000"

    /** 从锁屏应用抽屉启动一个入口组件：走副屏默认自由窗口，返回执行摘要用于日志。 */
    suspend fun launchComponentOnDisplay(displayId: Int, component: String): String {
        val r = runCatching { ShizukuTools.exec(reorderStartCommand(displayId, component), 6_000) }.getOrNull()
        return "exit=${r?.code} out=${r?.out?.trim()?.replace('\n', ' ')?.take(100)} " +
            "err=${r?.err?.trim()?.replace('\n', ' ')?.take(80)}"
    }

    suspend fun bringTaskToFront(task: DeckTask, displayId: Int): String {
        data class Attempt(val via: String, val command: String, val allowNewTaskId: Boolean)
        val known = taskComponent(task)
        val attempts = buildList {
            add(Attempt("task_focus", "am task focus ${task.taskId}", false))
            add(Attempt("task_move_to_front", "am task move-to-front ${task.taskId}", false))
            if (known != null) {
                add(Attempt("am_start_reorder", reorderStartCommand(displayId, known), true))
            }
        }
        var last = "no_attempt"
        suspend fun tryAttempt(attempt: Attempt): String? {
            val r = runCatching { ShizukuTools.exec(attempt.command, 4_000) }.getOrNull()
            last = "${attempt.via}(exit=${r?.code} out=${r?.out?.trim()?.take(60)} err=${r?.err?.trim()?.take(40)})"
            if (r == null || commandFailed(r.code, r.out, r.err)) return null
            var top: DeckTask? = null
            for (poll in 0 until 5) {
                kotlinx.coroutines.delay(if (poll == 0) 150 else 140)
                top = runCatching { topTaskFast(displayId) }.getOrNull()
                val matched = top != null && (
                    top.taskId == task.taskId ||
                        (attempt.allowNewTaskId && top.packageName == task.packageName))
                if (matched) return "${attempt.via} top=${top?.taskId} pkg=${top?.packageName}"
                if (top != null && top.activity?.contains("CarRecentsActivity") != true &&
                    top.packageName != SELF_PACKAGE) break
            }
            return null
        }
        for (attempt in attempts) tryAttempt(attempt)?.let { return it }
        // 只有在 task focus / move-to-front 都不可用时才去解析桌面入口，避免正常切换多出一次 shell 往返。
        if (known == null) {
            val resolved = resolveLauncherComponent(task.packageName)
            if (resolved != null) {
                tryAttempt(Attempt("am_start_resolved", reorderStartCommand(displayId, resolved), true))
                    ?.let { return it }
            }
        }
        return "failed last=$last"
    }

    /** 关闭/清理单个任务；`am stack remove` 失败时退回 `am task remove`。 */
    suspend fun removeTask(taskId: Int): Boolean {
        for (command in listOf("am stack remove $taskId", "am task remove $taskId")) {
            val r = runCatching { ShizukuTools.exec(command, 4_000) }.getOrNull() ?: continue
            if (!commandFailed(r.code, r.out, r.err)) return true
        }
        return false
    }

    /** 一次过滤 dump 同时拿到顶层任务和全部可见自由窗口，供轮询循环做多窗口蒙版。 */
    suspend fun taskSnapshotFast(displayId: Int): TaskSnapshot? {
        val out = runCatching { ShizukuTools.exec(TASK_DUMP_COMMAND, 4_000).out }.getOrNull()
            ?: return null
        return parseTaskSnapshotFromActivities(out, displayId)
    }

    /** 用过滤后的 `dumpsys activity activities` 轻量读取副屏最上层任务，含 taskId 和真实 bounds。 */
    suspend fun topTaskFast(displayId: Int): DeckTask? = taskSnapshotFast(displayId)?.top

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
                mode = Regex("""\bmode=(\w+)\b""").find(line)?.groupValues?.get(1),
            )
            if (line.contains("visible=true")) return task
            if (fallback == null) fallback = task
        }
        return fallback
    }

    internal fun parseTopPackage(out: String, displayId: Int): String? =
        parseTopTask(out, displayId)?.packageName

    /** 副屏当前生效的密度（dpi）：优先 `wm density -d`，异常值回退到按分辨率推算的设计密度。 */
    suspend fun displayDensity(displayId: Int, screenW: Int, screenH: Int): Int {
        val out = runCatching { ShizukuTools.exec("wm density -d $displayId", 4_000).out }.getOrDefault("")
        val reported = Regex("""Override density:\s*(\d+)""").find(out)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""Physical density:\s*(\d+)""").find(out)?.groupValues?.get(1)?.toIntOrNull()
        val expected = DexDisplayDensity.forDisplay(screenW, screenH)
        return reported?.takeIf { it in (expected * 0.6f).toInt()..(expected * 1.5f).toInt() } ?: expected
    }

    /**
     * 任务密度是否与副屏明显失配（纯逻辑，可 JVM 单测）。
     * 应用任务从手机主屏（600dpi）被系统迁到车机副屏（170dpi）时，部分应用（微信等）
     * 不重建 Activity，沿用旧密度布局，表现为字体/控件被放大、聊天列表看不到。
     */
    internal fun isStaleTaskDensity(taskDpi: Int?, displayDpi: Int): Boolean {
        if (taskDpi == null || taskDpi <= 0 || displayDpi <= 0) return false
        val diff = kotlin.math.abs(taskDpi - displayDpi)
        return diff > displayDpi * 0.35
    }

    /**
     * 顶层任务是否还在用旧屏的布局状态，需要冷启动重建（纯逻辑，可 JVM 单测）。
     *
     * 除了 CurrentConfiguration 密度失配，还识别两种 One UI 9 上的“静默迁移”：
     * - 顶层 Activity 仍挂着 fixedRotationConfig（手机竖屏 600dpi / 1440×3120），
     *   task 已被 resize 到副屏 170dpi 也不会自己换配置；
     * - 系统标记 displayChangedWithoutRestart=true（任务从手机屏搬到车机屏但 Activity 没重建）。
     *   微信这类自己缓存了旧屏尺寸/密度的应用会继续按旧密度画，表现为关怀模式巨型界面；
     *   网易云播放页从手机迁过来时封面/黑胶/歌词等子视图也会沿用旧屏状态而空白，需要冷启动恢复。
     *   其它页面（如网易云首页/列表）能正常响应配置变化，不强行重启，避免打断正在播放的音乐。
     */
    internal fun isStaleTask(
        task: DeckTask,
        displayDpi: Int,
        screenW: Int = 0,
        screenH: Int = 0,
    ): Boolean {
        if (isStaleTaskDensity(task.densityDpi, displayDpi)) return true
        if (isStaleTaskDensity(task.fixedRotationTransformDpi, displayDpi)) return true
        // 固定旋转配置的 mBounds 比车机副屏还大，只可能是手机主屏（如 1440×3120）的旧竖屏配置；
        // 真实 dump 里 fixedRotationConfig 的密度常写成 ?density（没有数字），所以还要按尺寸兜底判断。
        if (screenW > 0 && screenH > 0 &&
            (task.fixedRotationWidth > screenW + 16 || task.fixedRotationHeight > screenH + 16)
        ) return true
        if (task.displayChangedWithoutRestart) {
            if (task.packageName == DexWindowProfilePolicy.WECHAT_PACKAGE) return true
            if (task.packageName == DexWindowProfilePolicy.NETEASE_PACKAGE &&
                task.activity?.contains("PlayerActivity", ignoreCase = true) == true
            ) return true
        }
        return false
    }

    /**
     * 识别“标记 fullscreen、实际 bounds 却是带偏移的小自由窗”的损坏任务。
     * 真车锁屏下启动微信时出现过 mode=fullscreen + bounds=[400,40][1040,664]（640x624），
     * 界面被按全屏/自由窗混合状态绘制导致顶部控件重复、内容放大裁切；正常全屏任务从 (0,0)
     * 起且宽度接近屏幕宽，因此用左上偏移 + 明显偏窄 + 高度未占满作为低误报判据。
     */
    internal fun isCorruptedFullscreenTask(task: DeckTask, screenW: Int, screenH: Int): Boolean {
        if (task.mode != "fullscreen" || screenW <= 0 || screenH <= 0) return false
        val w = task.right - task.left
        val h = task.bottom - task.top
        if (w <= 0 || h <= 0) return false
        val insetFromOrigin = task.left > screenW / 20 || task.top > screenH / 10
        val tooNarrow = w < (screenW * 0.80f).toInt()
        val notFullHeight = h < (screenH * 0.95f).toInt()
        return insetFromOrigin && tooNarrow && notFullHeight
    }

    /**
     * 任务栏 Home：把副屏上仍可见的 freeform/multi-window 任务逐个最小化到任务栏。
     * One UI 9 的 DeX 桌面上点 Home 只会把桌面聚焦到后面，自由窗口不会收起；这里复用
     * DexTaskBinder(IMultiTaskingBinder.minimizeTaskById) 的 shell 兜底，让 Home 真正露出桌面。
     * 仅处理 freeform/multi-window，不碰正常 fullscreen、桌面、自身和 Recents。
     */
    suspend fun minimizeVisibleFreeforms(displayId: Int): Int {
        val snapshot = runCatching { taskSnapshotFast(displayId) }.getOrNull() ?: return 0
        val ids = LinkedHashSet<Int>()
        fun consider(task: DeckTask?) {
            if (task == null) return
            if (task.taskId <= 0 || task.packageName == LAUNCHER_PACKAGE || task.packageName == SELF_PACKAGE) return
            if (task.taskType == "home" || task.taskType == "recents") return
            if (task.mode != "freeform" && task.mode != "multi-window") return
            ids += task.taskId
        }
        consider(snapshot.top)
        snapshot.visibleFreeforms.forEach(::consider)
        var okCount = 0
        for (taskId in ids) {
            if (runCatching { DexTaskBinder.minimizeTask(taskId) }.getOrDefault(false)) okCount++
        }
        if (okCount > 0) DexLockTaskbar.requestRefresh()
        return okCount
    }

    private val staleDisplayPattern = Regex("""^Display #(\d+)""")
    private val staleTaskPattern = Regex("""^\s*\*\s*Task\{""")
    private val staleAppPkgPattern = Regex("""\* Task\{[^}]*\bA=\d+:([A-Za-z0-9_.]+)""")
    private val staleIntentPkgPattern = Regex("""\* Task\{[^}]*\bI=([A-Za-z0-9_.]+)/""")
    private val staleDensityPattern = Regex("""CurrentConfiguration=\{.*?(\d+)dpi\b""")

    /**
     * 从过滤后的 `dumpsys activity activities` 中找出仍停留在 overlay 屏、但当前配置密度与
     * 该 overlay 屏明显不符（沿用手机主屏 600dpi 等）的应用包。这类任务在 overlay 屏移除时
     * 会被系统搬回手机主屏且不重建布局（微信只剩标题栏/底栏或横屏放大）。
     * 排除桌面 launcher、自身与系统 UI；overlayDpiById 为 overlay displayId -> dpi。
     */
    internal fun staleOverlayTaskPackages(
        dump: String,
        overlayDpiById: Map<Int, Int>,
        excludePackages: Set<String> = emptySet(),
    ): Set<String> {
        if (overlayDpiById.isEmpty() || dump.isBlank()) return emptySet()
        var display = -1
        var currentPkg: String? = null
        var currentDensity: Int? = null
        val targets = LinkedHashSet<String>()
        fun flush() {
            val pkg = currentPkg
            val dpi = currentDensity
            val overlayDpi = overlayDpiById[display] ?: 0
            if (!pkg.isNullOrBlank() && dpi != null && overlayDpi > 0 &&
                isStaleTaskDensity(dpi, overlayDpi) &&
                pkg != LAUNCHER_PACKAGE && pkg !in excludePackages &&
                pkg != "android" && !pkg.startsWith("com.android.systemui")
            ) {
                targets += pkg
            }
            currentPkg = null
            currentDensity = null
        }
        for (line in dump.lineSequence()) {
            val header = staleDisplayPattern.find(line)
            if (header != null) {
                flush()
                display = header.groupValues[1].toIntOrNull() ?: -1
                continue
            }
            if (staleTaskPattern.find(line) != null) {
                flush()
                if (display in overlayDpiById) {
                    currentPkg = staleAppPkgPattern.find(line)?.groupValues?.get(1)
                        ?: staleIntentPkgPattern.find(line)?.groupValues?.get(1)
                }
                continue
            }
            if (display !in overlayDpiById || currentPkg == null || currentDensity != null) continue
            staleDensityPattern.find(line)?.groupValues?.get(1)?.toIntOrNull()?.let { currentDensity = it }
        }
        flush()
        return targets
    }

    /**
     * 在指定副屏上“全新”启动该包：先 force-stop 清掉从其它显示迁来的旧任务（会保留旧密度
     * 配置），再在目标副屏冷启动，让它按副屏密度重新建立窗口布局与渲染。
     */
    suspend fun relaunchFreshOnDisplay(displayId: Int, packageName: String): String {
        if (packageName.isBlank() || packageName == LAUNCHER_PACKAGE) return "skip $packageName"
        runCatching { ShizukuTools.exec("am force-stop $packageName", 6_000) }
        kotlinx.coroutines.delay(300)
        val resolve = runCatching {
            ShizukuTools.exec(
                "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.LAUNCHER $packageName",
                4_000,
            ).out
        }.getOrDefault("")
        val comp = resolve.lineSequence().map { it.trim() }
            .lastOrNull { it.contains('/') && !it.contains(' ') && it.startsWith(packageName) }
        val cmd = if (comp != null) {
            "am start --display $displayId --user 0 --windowingMode 5 -n $comp"
        } else {
            "am start --display $displayId --user 0 --windowingMode 5 -a android.intent.action.MAIN " +
                "-c android.intent.category.LAUNCHER -p $packageName"
        }
        val result = runCatching { ShizukuTools.exec(cmd, 8_000) }.getOrNull()
        return "relaunch pkg=$packageName display=$displayId comp=${comp ?: "?"} exit=${result?.code} " +
            "out=${result?.out?.trim()?.take(80)}"
    }

    /**
     * 屏幕宽高 + 任务栏高度，进会话时取一次即可（DPI/分辨率固定）。
     * [knownTaskbar] > 0 时直接复用会话启动时实测的任务栏高度，省掉一次完整的
     * `wm size` + `wm density` + `dumpsys window windows`；<= 0 时现场测量。
     */
    suspend fun geometry(context: Context, displayId: Int, knownTaskbar: Int = 0): Triple<Int, Int, Int>? {
        val (w, h) = displaySize(displayId) ?: return null
        val bar = if (knownTaskbar > 0) knownTaskbar else taskbarHeight(context, displayId)
        if (bar <= 0 || h <= bar * 2) return null
        return Triple(w, h, bar)
    }

    /**
     * 用户主动最大化时，把窗口收敛到「满屏宽 × (屏幕高 - 任务栏高)」。
     *
     * 三星 DeX 标题栏的放大/还原是系统自带功能（点一下满屏、再点一下还原），
     * 不能每轮都强制 resize，否则还原会被顶回去。规则：
     * - 用户点放大 → 系统放到整屏高（会压住任务栏）→ 这里收敛一次到任务栏之上
     * - 用户点还原 → 窗口变小 → 完全不动，尊重系统的还原尺寸
     * - 新开的 freeform 窗口 → 保持 DeX 默认 bounds，不再开窗后 `am task resize` 二次拉大，
     *   避免应用先按小窗排版、再被拉宽导致剧烈缩放；由 CarUiCaster 自己拉起的应用也不再
     *   强制 `--windowingMode 1`，统一跟随副屏 mode 5 以自由窗口打开
     */
    suspend fun fitTask(task: DeckTask, w: Int, h: Int, bar: Int): String? {
        // 仅 freeform / multi-window 任务能用 `am task resize` 改变边界；fullscreen 任务
        // 由 DexTaskbarWindow 的 navigationBars inset 自动让出任务栏高度。若对 fullscreen
        // 任务调用 resize，mBounds 永远停在 1080 高，会导致每轮 watch 反复执行无效命令。
        if (task.mode != "freeform" && task.mode != "multi-window") return null
        val targetH = (h - bar).coerceAtLeast(h / 2)
        if (task.right >= w - 8 && kotlin.math.abs(task.bottom - targetH) <= 8) return null
        // 新开的 freeform 窗口保持 DeX 系统给的初始 bounds：过去启动后再 `am task resize`
        // 拉满到 1280x664，应用先按小窗布局、再二次重排，肉眼就是打开瞬间剧烈缩放。
        // 现在只对用户主动最大化的窗口（bottom 接近整屏高）收敛一次到任务栏之上；
        // 自己拉起的应用统一跟随副屏 mode 5 自由窗口，不再强制全屏直开。
        if (!shouldConvergeMaximizedTask(task.bottom, h)) return null
        val out = runCatching {
            ShizukuTools.exec("am task resize ${task.taskId} 0 0 $w $targetH", 4_000).out
        }.getOrNull()
        return "最大化收敛 task=${task.taskId} from=[${task.right}x${task.bottom}] target=[${w}x$targetH] bar=$bar out=${out?.take(30)}"
    }

    /** 仅用户已最大化的窗口（bottom 接近整屏高）需要把底部收进任务栏上方；普通新开窗不动。 */
    internal fun shouldConvergeMaximizedTask(bottom: Int, screenH: Int): Boolean =
        bottom >= screenH - 6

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
        val reportedDpi = Regex("""Override density:\s*(\d+)""").find(densityOut)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("""Physical density:\s*(\d+)""").find(densityOut)?.groupValues?.get(1)?.toIntOrNull()
        // 虚拟屏由 DexDisplayDensity 按短边等比设置密度（720p=180、1080p=270）。
        // `wm density -d` 在虚显刚创建/不支持 -d 时可能回退成手机主屏 600dpi，
        // 不能让它把 56dp 估算放大到 180px，否则又会把应用压成中间一条。
        val expectedDpi = DexDisplayDensity.forDisplay(screenW, screenH)
        val dpi = reportedDpi?.takeIf { it in (expectedDpi * 0.6f).toInt()..(expectedDpi * 1.5f).toInt() }
            ?: expectedDpi
        val rawEstimate = ((56L * dpi) / 160L).toInt()
        // 任务栏高度按设计不会超过屏幕高度的 12%（720p 63px、1080p 94px）。
        val maxEstimate = (screenH * 0.12f).toInt().coerceAtLeast(48)
        val estimate = rawEstimate.coerceIn(40, maxEstimate)
        // 只回传解析需要的行（窗口头 / displayId / frame / taskbar 关键字），把 ~200KB 的全量
        // dumpsys 输出缩到几 KB：Shizuku 管道传输与字符串解析都更快，解析规则完全不变。
        val dump = runCatching {
            ShizukuTools.exec(
                "dumpsys window windows | grep -iE " +
                    "'Window #|mDisplayId=|mFrame=\\[|frame=\\[|taskbar|task_bar'",
                8_000,
            ).out
        }.getOrDefault("")
        if (dump.isBlank()) return 56
        // 三星 DeX 原生任务栏窗口实测为 fillx56（56px）；找不到时也按 56px 兜底，
        // 不能用 56dp 估算的 94px 吞掉底部 40px 应用内容。
        return parseTaskbarHeight(dump, displayId, screenW, screenH, estimate) ?: 56
    }

    private val windowBlockHeader = Regex("""(?m)^[ \t]*Window #\d+ Window\{""")
    private val windowBlockDisplay = Regex("""(?m)^\s*mDisplayId=(\d+)\b""")
    private val windowBlockFrame = Regex("""(?:^|\s)(?:mFrame|frame)=\[(-?\d+),(-?\d+)\]\[(-?\d+),(-?\d+)\]""")

    /**
     * 从 `dumpsys window windows` 里挑任务栏高度。
     *
     * 必须按 Window 块解析并只认目标 display：真实 dumpsys 的窗口名在 `Window #...` 行，
     * `mFrame`/`frame` 和 `mDisplayId` 在后续行，不能按单行匹配；否则会误采主屏或其它
     * 虚拟屏的底部窗口，把应用压成错误高度。窗口高度还需与 56dp 估算值量级相符，
     * 拒绝 180px 之类的扩展区域窗口。
     */
    internal fun parseTaskbarHeight(
        dump: String,
        displayId: Int,
        screenW: Int,
        screenH: Int,
        estimate: Int,
    ): Int? {
        var best: Int? = null
        for (block in windowBlockHeader.splitToSequence(dump).drop(1)) {
            if (windowBlockDisplay.find(block)?.groupValues?.get(1)?.toIntOrNull() != displayId) continue
            // 一个 WindowState 块里有多组 frame（mFrame/frame/内容 frame）；优先用真实窗口 frame。
            val frames = windowBlockFrame.findAll(block).mapNotNull { match ->
                val left = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val top = match.groupValues[2].toIntOrNull() ?: return@mapNotNull null
                val right = match.groupValues[3].toIntOrNull() ?: return@mapNotNull null
                val bottom = match.groupValues[4].toIntOrNull() ?: return@mapNotNull null
                Triple(left, top, right to bottom)
            }.toList()
            if (frames.isEmpty()) continue
            val named = block.contains("Taskbar", ignoreCase = true) ||
                block.contains("task_bar", ignoreCase = true)
            for ((left, top, rb) in frames) {
                val (right, bottom) = rb
                val h = bottom - top
                val w = right - left
                if (h !in 24..200) continue
                val fullWidth = w >= screenW * 0.8f
                val atBottom = bottom >= screenH - 8 && top >= screenH * 0.8f
                // 三星 DeX 任务栏常固定约 56px（不随虚拟屏 DPI 等比放大）；下界只要求
                // 是正常任务栏高度，上界仍按 56dp 估算拦截 180px 扩展区域/异常窗口。
                val plausible = h >= 36 && h <= (estimate * 1.55f).toInt()
                if (plausible && atBottom && (fullWidth || named)) {
                    best = maxOf(best ?: 0, h)
                }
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
            if (containsPackageToken(line, packageName)) return id
        }
        return null
    }

    /** 包名必须完整命中，避免 com.ss.android.ugc.aweme 误命中 ...aweme.lite 等更长包名。 */
    internal fun containsPackageToken(text: String, packageName: String): Boolean {
        if (packageName.isEmpty()) return false
        var from = 0
        while (true) {
            val idx = text.indexOf(packageName, from)
            if (idx < 0) return false
            val end = idx + packageName.length
            val next = if (end < text.length) text[end] else ' '
            val prev = if (idx > 0) text[idx - 1] else ' '
            val nextOk = !next.isLetterOrDigit() && next != '_' && next != '.'
            val prevOk = !prev.isLetterOrDigit() && prev != '_' && prev != '.'
            if (nextOk && prevOk) return true
            from = idx + 1
        }
    }

    /**
     * 判断副屏最上层是哪个包。优先走轻量过滤 dump；失败时退回完整 activity dump。
     * DeX 桌面本体就是三星桌面的 SecondaryLauncher，用它判断“桌面是否在前”。
     */
    suspend fun topPackage(displayId: Int): String? {
        topTaskFast(displayId)?.packageName?.let { if (it.isNotBlank()) return it }
        return topTask(displayId).packageName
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
        val nextDisplay = dump.indexOf("\nDisplay #", start + marker.length)
        val nextState = dump.indexOf("\nActivityTaskSupervisor state:", start + marker.length)
        val end = listOf(nextDisplay, nextState).filter { it >= 0 }.minOrNull()
        return if (end == null) dump.substring(start) else dump.substring(start, end)
    }
}
