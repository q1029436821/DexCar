package io.github.q1029436821.dexcar.carui

internal object ProjectedActivityDiagnostics {
    private val displayHeader = Regex("""^\s*Display\s+#(\d+)\b""")
    private val activityHeader = Regex("""^\s*\*\s+Hist\s+#\d+:\s+ActivityRecord\{\S+\s+u\d+\s+(\S+)""")
    private val taskHeader = Regex("""^\s*\*\s+Task\{""")
    private val nowVisible = Regex("""\bnowVisible=(true|false)\b""")
    private val visibleRequested = Regex("""\bmVisibleRequested=(true|false)\b""")
    private val windowHeader = Regex("""(?m)^[ \t]*Window #\d+ Window\{""")
    private val windowDisplay = Regex("""(?m)^\s*mDisplayId=(\d+)\b""")
    private val windowVisibility = Regex("""(?m)^\s*isVisible=(true|false)\b""")
    private val windowTitle = Regex("""^\S+ u\d+ (.+?)\}:""")
    private val component = Regex("""[A-Za-z][\w]*(?:\.[\w]+)+/[\w.$]+""")
    private val windowOwner = Regex("""(?m)^\s*mOwnerUid=[^\n]*?\bpackage=([\w.]+)\b""")
    private val windowType = Regex("""\bty=([A-Z_0-9]+)\b""")
    private val KNOWN_WINDOW_TITLES = setOf(
        "KeyguardPresentation", "Keyguard", "NotificationShade", "NotificationPanel", "NotificationCenter",
        "StatusBar", "NavigationBar",
    )
    private val NOTIFICATION_SHADE_LABELS = setOf(
        "NotificationShade", "NotificationPanel", "NotificationCenter",
    )

    private const val LAUNCHER_PACKAGE = "com.sec.android.app.launcher"

    internal data class OverlayState(
        val taskSwitcher: Boolean = false,
        val notificationShade: Boolean = false,
        /**
         * 窗口 Z 序里最上面的应用窗口是不是三星 DeX 桌面：
         * true=桌面在前，false=其它应用窗口在前，null=窗口列表里没读到应用窗口（保留任务栈判断）。
         */
        val desktopInFront: Boolean? = null,
    )

    internal data class VisibleWindow(
        val label: String,
        val owner: String,
        val type: String,
        /** Window 头里的原始标题；未知窗口不会显示到诊断日志，但可用于识别 DeX 覆盖面板。 */
        val title: String = label,
    ) {
        private val launcherOwned: Boolean
            get() = owner == LAUNCHER_PACKAGE || title.startsWith(LAUNCHER_PACKAGE) ||
                title.contains("honeyspace", ignoreCase = true)

        val isKeyguard: Boolean get() = owner == "com.android.systemui" &&
            (type == "KEYGUARD_DIALOG" || label == "KeyguardPresentation" || label == "Keyguard")

        /** 三星原生 DeX 底部任务栏（owner=launcher, ty=NAVIGATION_BAR_PANEL）。 */
        val isNativeNavigationBarPanel: Boolean
            get() = launcherOwned && type == "NAVIGATION_BAR_PANEL"

        /** 三星 DeX 原生多任务中心：launcher 的 PanelWindow，窗口标题固定为 Task Switcher。 */
        val isTaskSwitcher: Boolean
            get() = title.contains("Task Switcher", ignoreCase = true) ||
                title.contains("TaskSwitcher", ignoreCase = true) ||
                label.contains("Task Switcher", ignoreCase = true) ||
                label.contains("TaskSwitcher", ignoreCase = true) ||
                (launcherOwned && (title.contains("Recents", ignoreCase = true) ||
                    label.contains("Recents", ignoreCase = true)))

        /**
         * DeX 通知/快捷设置/媒体面板：HoneySpace 的 Pot 覆盖窗口。
         *
         * 真机实测（One UI 8 / Android 16）：通知面板是 owner=launcher、ty=KEYGUARD_DIALOG 的
         * 普通窗口，且被 R8 混淆成 m5.O / V4.c 这类短类名——类名随进程变化，不能靠标题匹配；
         * 任务栏时钟弹出的日历/电池小弹层也是同一类窗口（帧位置不同，同样是混淆类名）。
         * 部分版本/机型上是 ty=STATUS_BAR_PANEL、标题 NotificationPanelPot 等。
         * 任务栏本身是 NAVIGATION_BAR_PANEL，桌面 Activity 是 BASE_APPLICATION，不会命中。
         * launcher 自己的 KEYGUARD_DIALOG 若不是组件名就是 Pot 面板，因此按 owner+type 兜底识别；
         * 标题为组件名的窗口（如 launcher 的 Activity 窗口）仍排除在外。
         */
        val isDexPanel: Boolean
            get() = !isTaskSwitcher &&
                (launcherOwned && (type == "STATUS_BAR_PANEL" ||
                    (type == "KEYGUARD_DIALOG" && !component.matches(title)) ||
                    title.contains("PanelPot", ignoreCase = true) ||
                    title.contains("dexpanel", ignoreCase = true) ||
                    title.contains("dexpane", ignoreCase = true))) ||
                (type == "STATUS_BAR_PANEL" &&
                    (title.contains("Pot", ignoreCase = true) ||
                        title.contains("Notification", ignoreCase = true) ||
                        title.contains("Quick", ignoreCase = true) ||
                        title.contains("Panel", ignoreCase = true) ||
                        title.contains("DexPane", ignoreCase = true)))

        /** 通知栏/快捷面板是覆盖窗口，不会出现在 Activity 任务栈里。 */
        val isNotificationShade: Boolean get() =
            label in NOTIFICATION_SHADE_LABELS || title in NOTIFICATION_SHADE_LABELS ||
                (owner == "com.android.systemui" &&
                    (type.contains("NOTIFICATION_SHADE", ignoreCase = true) ||
                        type.contains("NOTIFICATION_PANEL", ignoreCase = true))) ||
                isDexPanel
    }

    fun describeWindow(dump: String, displayId: Int): String = visibleWindow(dump, displayId)?.let {
        "topWindow=${it.label} owner=${it.owner} type=${it.type}"
    } ?: "topWindow=unknown"

    /** WindowManager lists windows in descending Z order, including non-activity overlays. */
    fun visibleWindows(dump: String, displayId: Int): List<VisibleWindow> {
        val out = ArrayList<VisibleWindow>(4)
        for (window in windowHeader.splitToSequence(dump).drop(1)) {
            if (windowDisplay.find(window)?.groupValues?.get(1)?.toIntOrNull() != displayId) continue
            when (windowVisibility.find(window)?.groupValues?.get(1)) {
                "false" -> continue
                "true" -> Unit
                // 输出被截断时无法确定后面的窗口是否可见，不能继续猜测。
                else -> break
            }
            val title = windowTitle.find(window)?.groupValues?.get(1).orEmpty()
            val label = when {
                component.matches(title) -> title
                title in KNOWN_WINDOW_TITLES -> title
                else -> "unnamed"
            }
            val owner = windowOwner.find(window)?.groupValues?.get(1) ?: "unknown"
            val type = windowType.find(window)?.groupValues?.get(1) ?: "unknown"
            out += VisibleWindow(label, owner, type, title)
        }
        return out
    }

    /** 同时识别 DeX 原生多任务中心与通知/快捷设置面板，供桌面状态与触摸路由使用。 */
    fun overlayState(dump: String, displayId: Int): OverlayState {
        var taskSwitcher = false
        var shade = false
        val windows = visibleWindows(dump, displayId)
        for (window in windows) {
            if (window.isTaskSwitcher) taskSwitcher = true
            else if (window.isNotificationShade) shade = true
        }
        // 窗口列表按 Z 序从顶到底排列。Samsung 多窗口/锁屏后任务栈仍常把旧自由窗口标成
        // visible=true，单看 Activity 任务栈会把桌面误判成应用；这里以最上面那个
        // BASE_APPLICATION 窗口的属主为准，桌面窗口在最前才算桌面真正可见。
        val topAppWindow = windows.firstOrNull {
            it.type == "BASE_APPLICATION" || it.type == "APPLICATION"
        }
        val desktopInFront = when {
            topAppWindow == null -> null
            topAppWindow.isTaskSwitcher || topAppWindow.isKeyguard -> false
            topAppWindow.owner == LAUNCHER_PACKAGE && !topAppWindow.isDexPanel -> true
            else -> false
        }
        return OverlayState(taskSwitcher, shade, desktopInFront)
    }

    fun hasVisibleTaskSwitcher(dump: String, displayId: Int): Boolean =
        visibleWindows(dump, displayId).any { it.isTaskSwitcher }

    fun visibleWindow(dump: String, displayId: Int): VisibleWindow? =
        visibleWindows(dump, displayId).firstOrNull()

    /** 目标副屏上是否正展开通知栏/快捷设置面板（含锁屏外的普通通知面板）。 */
    fun hasVisibleNotificationShade(dump: String, displayId: Int): Boolean =
        visibleWindows(dump, displayId).any { it.isNotificationShade }

    /** 目标副屏上是否确认可见三星原生 DeX 底部任务栏。 */
    fun hasVisibleNativeNavigationBar(dump: String, displayId: Int): Boolean =
        visibleWindows(dump, displayId).any { it.isNativeNavigationBarPanel }

    fun describe(dump: String, displayId: Int): String {
        val displayLines = dump.lineSequence()
            .dropWhile { displayHeader.find(it)?.groupValues?.get(1)?.toIntOrNull() != displayId }
            .drop(1)
            .takeWhile { !displayHeader.containsMatchIn(it) }
            .iterator()
        while (displayLines.hasNext()) {
            val component = activityHeader.find(displayLines.next())?.groupValues?.get(1) ?: continue
            var drawn = "unknown"
            var requested = "unknown"
            while (displayLines.hasNext()) {
                val line = displayLines.next()
                if (activityHeader.containsMatchIn(line) || taskHeader.containsMatchIn(line)) break
                nowVisible.find(line)?.let { drawn = it.groupValues[1] }
                visibleRequested.find(line)?.let { requested = it.groupValues[1] }
            }
            return "topActivity=$component nowVisible=$drawn visibleRequested=$requested"
        }
        return "topActivity=unknown visibility=unknown"
    }
}
