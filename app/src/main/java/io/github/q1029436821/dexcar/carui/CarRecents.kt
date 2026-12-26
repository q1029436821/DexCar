package io.github.q1029436821.dexcar.carui

import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Point
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.OnBackPressedDispatcherOwner
import androidx.activity.compose.BackHandler
import androidx.activity.setViewTreeOnBackPressedDispatcherOwner
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Apps
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import io.github.q1029436821.dexcar.R
import io.github.q1029436821.dexcar.session.DexCarRepo
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val PanelBgTop = Color(0xFF090B10)
private val PanelBgBottom = Color(0xFF10141D)
private val CardFill = Color(0xFF161B25)
private val CardFillPressed = Color(0xFF222A3A)
private val CardBorder = Color(0xFF2A3242)
private val CardBorderPressed = Color(0xFFFFA43D)
private val PanelAccent = Color(0xFFFF9F1C)
private val PanelAccentInk = Color(0xFF171006)
private val PanelInk = Color(0xFFF5F7FB)
private val PanelInkDim = Color(0xFF9AA3B2)
private val PanelInkFaint = Color(0xFF6B7585)
private val PanelGreen = Color(0xFF45C08A)
private val FallbackAvatarColors = listOf(
    Color(0xFF3B82F6), Color(0xFF8B5CF6), Color(0xFFEC4899), Color(0xFF14B8A6),
    Color(0xFFF59E0B), Color(0xFFEF4444), Color(0xFF22C55E), Color(0xFF6366F1),
)
private val CardShape = RoundedCornerShape(20.dp)
private val PillShape = RoundedCornerShape(15.dp)

/**
 * 自建多任务面板与 CarUiCaster 之间的进程内桥梁。
 *
 * 面板以 [Presentation] 直接叠加在 DeX 虚拟屏顶层（窗口高度避开底部任务栏），
 * 不再启动独立 Activity 抢占 DeX 任务栈，因此不会被全屏/自由窗口应用压住，也不用等待
 * am start / move-to-front / focus 轮询。所有公开方法可在 IO 线程调用，窗口操作统一 post 到主线程。
 */
internal object CarRecentsPanel {
    private val main: Handler by lazy { Handler(Looper.getMainLooper()) }

    @Volatile
    private var presentation: RecentsPresentation? = null

    @Volatile
    private var displayId: Int = -1

    /** 打开面板前是否停在桌面；从桌面打开又原样关闭时，可立刻恢复桌面鼠标语义，不用等回读。 */
    @Volatile
    private var desktopBeforeOpen: Boolean = false

    /** 正在切换到某个应用任务：此时关闭面板后底层不是桌面，不能提前恢复桌面语义。 */
    @Volatile
    private var switchingAway: Boolean = false

    /** 显式关闭代数：每次真正关闭面板时递增；保留给调用方避免异步竞争。 */
    @Volatile
    var closeGeneration: Long = 0L
        private set

    fun markSwitchingAway() {
        switchingAway = true
    }

    fun cancelSwitchingAway() {
        switchingAway = false
    }

    /**
     * 在目标副屏顶层显示多任务面板。只创建 Presentation 窗口，不启动 Activity、不执行
     * dumpsys/am 轮询，首帧通常几十毫秒内可见。
     */
    suspend fun open(context: Context, target: Int, wasDesktop: Boolean, bottomInsetPx: Int): Boolean {
        if (target <= 0) return false
        if (isOpen(target)) return true
        return withContext(Dispatchers.Main.immediate) {
            if (isOpen(target)) return@withContext true
            val app = context.applicationContext ?: context
            val display = app.getSystemService(DisplayManager::class.java)?.getDisplay(target)
            val started = SystemClock.uptimeMillis()
            if (display == null || !display.isValid) {
                DexCarRepo.log("DEX: recents overlay open failed display=$target reason=display_unavailable")
                return@withContext false
            }
            // 面板出现前就退出桌面鼠标语义，避免首帧前触摸被当作桌面点击。
            DexDisplayState.setOverlays(false, false)
            DexDisplayState.markRecentsClosed()
            DexDisplayState.setDesktopVisible(false)
            val next = RecentsPresentation(app, display, target, bottomInsetPx) { reason ->
                close(target, reason)
            }
            next.setOnDismissListener { onPresentationDismissed(next) }
            displayId = target
            desktopBeforeOpen = wasDesktop
            switchingAway = false
            presentation = next
            try {
                next.show()
                if (!next.isShowing || displayId != target || presentation !== next) {
                    error("overlay not showing")
                }
                DexCarRepo.log(
                    "DEX: recents overlay open display=$target wasDesktop=$wasDesktop " +
                        "bottomInset=$bottomInsetPx costMs=${SystemClock.uptimeMillis() - started}",
                )
                true
            } catch (t: Throwable) {
                if (t is kotlinx.coroutines.CancellationException) throw t
                runCatching { if (next.isShowing) next.dismiss() }
                if (presentation === next) {
                    presentation = null
                    displayId = -1
                    desktopBeforeOpen = false
                }
                if (target == CarUiCaster.currentDisplayId && CarUiCaster.running) {
                    DexDisplayState.setDesktopVisible(wasDesktop)
                }
                DexCarRepo.log(
                    "DEX: recents overlay open failed display=$target " +
                        "err=${t.javaClass.simpleName}: ${t.message}",
                )
                false
            }
        }
    }

    private fun onPresentationDismissed(p: RecentsPresentation) {
        if (presentation !== p) return
        val id = displayId
        val restoreDesktop = desktopBeforeOpen && !switchingAway
        presentation = null
        displayId = -1
        desktopBeforeOpen = false
        switchingAway = false
        closeGeneration++
        if (restoreDesktop && id > 0 && id == CarUiCaster.currentDisplayId && CarUiCaster.running) {
            DexDisplayState.setDesktopVisible(true)
        }
        if (id > 0) CarUiCaster.onRecentsPanelClosed(id)
        DexCarRepo.log(
            "DEX: recents overlay closed display=$id reason=${p.closeReason} restoreDesktop=$restoreDesktop",
        )
    }

    fun isOpen(target: Int): Boolean = displayId == target && presentation != null

    /** 请求收起面板（非阻塞）。 */
    fun close(target: Int, reason: String = "request"): Boolean {
        if (displayId != target) return false
        val p = presentation ?: return false
        if (p.closing) return true
        closeGeneration++
        p.closeReason = reason
        p.closing = true
        val dismiss = Runnable {
            if (presentation === p) runCatching { p.dismiss() }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) dismiss.run() else main.post(dismiss)
        return true
    }

    /** 请求收起并等待面板真正离场，供任务栏三键 / 兜底逻辑使用。 */
    suspend fun closeAndAwait(target: Int, timeoutMs: Long = 900L): Boolean {
        if (!isOpen(target)) return true
        close(target, "await")
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            delay(20)
            if (!isOpen(target)) return true
        }
        close(target, "await_timeout")
        delay(60)
        return !isOpen(target)
    }

    /** 会话退出/重建时直接收起当前面板，避免旧 Presentation 叠在新会话画面上。 */
    fun closeCurrent(reason: String) {
        val target = displayId
        if (target > 0) close(target, reason)
    }

    /** 顶层任务是否就是本应用的多任务面板（保留给旧调用/测试；Presentation 模式不在任务栈中）。 */
    fun isRecentsTop(task: DexWindowControl.DeckTask?): Boolean =
        task != null && task.packageName == "io.github.q1029436821.dexcar" &&
            task.activity?.contains("CarRecentsActivity", ignoreCase = true) == true

    /** 纯解析辅助：从过滤后的 activity dump 里找本应用 CarRecentsActivity 的任务 id。 */
    internal fun findOwnRecentsTaskId(dump: String, target: Int): Int {
        var display = -1
        var candidate = -1
        var isTarget = false
        var found = -1
        fun flush() {
            if (display == target && isTarget && candidate > 0) found = candidate
        }
        for (line in dump.lineSequence()) {
            val dh = Regex("""^\s*Display #(\d+)""").find(line)
            if (dh != null) {
                flush()
                display = dh.groupValues[1].toIntOrNull() ?: -1
                candidate = -1
                isTarget = false
                continue
            }
            val tm = Regex("""^\s*\*\s*Task\{[^}]*#(\d+)""").find(line)
            if (tm != null) {
                flush()
                candidate = tm.groupValues[1].toIntOrNull() ?: -1
                isTarget = line.contains("io.github.q1029436821.dexcar") &&
                    line.contains("CarRecentsActivity", ignoreCase = true)
                continue
            }
            if (display == target && line.contains("CarRecentsActivity", ignoreCase = true)) {
                isTarget = true
            }
        }
        flush()
        return found
    }
}

private sealed interface RecentsUiState {
    data object Loading : RecentsUiState
    data class Ready(val rows: List<RecentAppRow>) : RecentsUiState
    data class Error(val message: String) : RecentsUiState
}

private data class RecentAppRow(
    val task: DexWindowControl.DeckTask,
    val label: String,
    val icon: ImageBitmap?,
    val avatarColor: Color,
)

private data class AppVisual(val label: String, val icon: ImageBitmap?)

private object RecentsVisualCache {
    private val cache = ConcurrentHashMap<String, AppVisual>()

    fun get(context: Context, packageName: String): AppVisual {
        cache[packageName]?.let { return it }
        val loaded = runCatching {
            val pm = context.applicationContext.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            val label = runCatching { pm.getApplicationLabel(info).toString() }
                .getOrNull()?.takeIf { it.isNotBlank() } ?: packageName.substringAfterLast('.')
            val drawable = runCatching { pm.getApplicationIcon(info) }.getOrNull()
            val bitmap = drawable?.let {
                runCatching {
                    val size = 112
                    val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    it.setBounds(0, 0, size, size)
                    it.draw(canvas)
                    bmp.asImageBitmap()
                }.getOrNull()
            }
            AppVisual(label, bitmap)
        }.getOrElse { AppVisual(packageName.substringAfterLast('.'), null) }
        cache[packageName] = loaded
        return loaded
    }

    internal fun avatarColorOf(packageName: String): Color {
        val index = (packageName.hashCode() and 0x7fffffff) % FallbackAvatarColors.size
        return FallbackAvatarColors[index]
    }
}

/**
 * Presentation 内的 Compose 状态控制器。点击卡片切换应用、清空任务和刷新逻辑都在这里，
 * 不再依赖 Activity 生命周期或 Task 栈。
 */
private class RecentsController(
    private val context: Context,
    private val displayId: Int,
    private val onCloseRequested: (String) -> Unit,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    var uiState by mutableStateOf<RecentsUiState>(RecentsUiState.Loading)
    var switchingTaskId by mutableStateOf<Int?>(null)
    var clearing by mutableStateOf(false)
    var statusMessage by mutableStateOf<String?>(null)
    private var loadJob: Job? = null
    private var statusJob: Job? = null
    @Volatile private var disposed = false

    fun reload() {
        if (disposed) return
        loadJob?.cancel()
        uiState = RecentsUiState.Loading
        val started = SystemClock.uptimeMillis()
        loadJob = scope.launch {
            val tasks = withContext(Dispatchers.IO) {
                runCatching { DexWindowControl.recentTasks(displayId) }.getOrElse { emptyList() }
            }
            val rows = withContext(Dispatchers.IO) {
                tasks.map { task ->
                    val visual = RecentsVisualCache.get(context.applicationContext, task.packageName)
                    RecentAppRow(
                        task = task,
                        label = visual.label,
                        icon = visual.icon,
                        avatarColor = RecentsVisualCache.avatarColorOf(task.packageName),
                    )
                }
            }
            if (disposed) return@launch
            uiState = RecentsUiState.Ready(rows)
            DexCarRepo.log(
                "DEX: recents loaded display=$displayId count=${rows.size} " +
                    "tasks=${rows.joinToString(",") { "${it.task.taskId}:${it.task.packageName}" }.take(220)} " +
                    "costMs=${SystemClock.uptimeMillis() - started}",
            )
        }
    }

    private fun showStatus(message: String) {
        statusMessage = message
        statusJob?.cancel()
        statusJob = scope.launch {
            delay(2_600)
            if (statusMessage == message) statusMessage = null
        }
    }

    fun switchTo(row: RecentAppRow) {
        if (disposed || switchingTaskId != null || clearing) return
        switchingTaskId = row.task.taskId
        val started = SystemClock.uptimeMillis()
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { DexWindowControl.bringTaskToFront(row.task, displayId) }
                    .getOrElse { "exception:${it.javaClass.simpleName}:${it.message}" }
            }
            val cost = SystemClock.uptimeMillis() - started
            val ok = result.startsWith("task_focus") || result.startsWith("task_move_to_front") ||
                result.startsWith("am_start_reorder")
            DexCarRepo.log(
                "DEX: recents switch display=$displayId task=${row.task.taskId} pkg=${row.task.packageName} " +
                    "ok=$ok costMs=$cost result=$result",
            )
            if (disposed) return@launch
            if (ok) {
                CarRecentsPanel.markSwitchingAway()
                onCloseRequested("switch")
            } else {
                CarRecentsPanel.cancelSwitchingAway()
                switchingTaskId = null
                showStatus(context.getString(R.string.car_recents_switch_failed))
            }
        }
    }

    fun clearAll() {
        val ready = uiState as? RecentsUiState.Ready ?: return
        if (disposed || clearing || switchingTaskId != null || ready.rows.isEmpty()) return
        clearing = true
        val started = SystemClock.uptimeMillis()
        scope.launch {
            val closed = withContext(Dispatchers.IO) {
                var count = 0
                for (row in ready.rows) {
                    if (runCatching { DexWindowControl.removeTask(row.task.taskId) }.getOrDefault(false)) count++
                }
                count
            }
            DexCarRepo.log(
                "DEX: recents clear-all display=$displayId closed=$closed/${ready.rows.size} " +
                    "costMs=${SystemClock.uptimeMillis() - started}",
            )
            if (disposed) return@launch
            clearing = false
            reload()
        }
    }

    fun dispose() {
        disposed = true
        loadJob?.cancel()
        statusJob?.cancel()
        scope.cancel()
    }
}

/**
 * 与 DexLockTaskbar 同级的顶层叠加窗：窗口高度 = 副屏高度 - 任务栏高度，底部任务栏保持可见可点。
 * TYPE_PRESENTATION 直接位于 DeX 应用之上，不受全屏/自由窗口任务栈顺序影响。
 */
private class RecentsPresentation(
    context: Context,
    display: Display,
    val targetDisplayId: Int,
    private val bottomInsetPx: Int,
    private val onCloseRequested: (String) -> Unit,
) : Presentation(context, display, R.style.Theme_DexCar) {
    private val owners = RecentsComposeOwners()
    private var controller: RecentsController? = null
    private var displayListener: DisplayManager.DisplayListener? = null

    @Volatile var closeReason: String = "dismiss"
    @Volatile var closing: Boolean = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val w = window ?: return
        val id = display?.displayId ?: -1
        if (id <= 0 || id != targetDisplayId || id != CarUiCaster.currentDisplayId || !CarUiCaster.running) {
            closeReason = "invalid_display"
            closing = true
            dismiss()
            return
        }
        setCancelable(false)
        w.setBackgroundDrawable(ColorDrawable(android.graphics.Color.TRANSPARENT))
        w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        w.addFlags(
            WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON or
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                // 窗口只占任务栏以上区域，且不能吞掉底部任务栏区域的触摸。
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        )
        w.setGravity(Gravity.TOP or Gravity.START)
        WindowCompat.setDecorFitsSystemWindows(w, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            w.attributes = w.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }
        val size = Point()
        @Suppress("DEPRECATION")
        display?.getRealSize(size)
        val panelHeight = (size.y - bottomInsetPx).takeIf { it > 0 } ?: size.y
        owners.restore(savedInstanceState)
        val ctrl = RecentsController(context, targetDisplayId) { reason -> onCloseRequested(reason) }
        controller = ctrl
        val root = android.widget.FrameLayout(context).apply {
            setBackgroundColor(android.graphics.Color.TRANSPARENT)
        }
        root.setViewTreeLifecycleOwner(owners)
        root.setViewTreeSavedStateRegistryOwner(owners)
        root.setViewTreeViewModelStoreOwner(owners)
        root.setViewTreeOnBackPressedDispatcherOwner(owners)
        val compose = ComposeView(context)
        root.addView(
            compose,
            android.widget.FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        compose.setContent {
            CarRecentsScreen(
                state = ctrl.uiState,
                switchingTaskId = ctrl.switchingTaskId,
                clearing = ctrl.clearing,
                statusMessage = ctrl.statusMessage,
                onSwitch = ctrl::switchTo,
                onRefresh = ctrl::reload,
                onClearAll = ctrl::clearAll,
                onClose = { onCloseRequested("button") },
                respectSystemInsets = false,
            )
        }
        setContentView(root)
        // 必须放在 setContentView 之后：窗口高度避开底部任务栏，原生任务栏保持可见可点。
        w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, panelHeight)
        registerDisplayListener(targetDisplayId)
        DexCarRepo.log(
            "DEX: recents overlay created display=$targetDisplayId " +
                "panelHeight=$panelHeight bottomInset=$bottomInsetPx",
        )
        ctrl.reload()
    }

    private fun registerDisplayListener(id: Int) {
        val manager = context.getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) {
                if (displayId == id && (display?.isValid != true || display?.displayId != id)) {
                    onCloseRequested("display_changed")
                }
            }
            override fun onDisplayRemoved(displayId: Int) {
                if (displayId == id) onCloseRequested("display_removed")
            }
        }
        runCatching { manager.registerDisplayListener(listener, Handler(Looper.getMainLooper())) }
        displayListener = listener
    }

    private fun unregisterDisplayListener() {
        displayListener?.let { listener ->
            runCatching { context.getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener) }
        }
        displayListener = null
    }

    override fun onStart() {
        super.onStart()
        owners.lifecycle.currentState = Lifecycle.State.RESUMED
    }

    override fun onStop() {
        try {
            unregisterDisplayListener()
            controller?.dispose()
            controller = null
            owners.destroy()
        } finally {
            super.onStop()
        }
    }

    private class RecentsComposeOwners : SavedStateRegistryOwner, ViewModelStoreOwner, OnBackPressedDispatcherOwner {
        override val lifecycle = LifecycleRegistry(this)
        override val viewModelStore = ViewModelStore()
        override val onBackPressedDispatcher = OnBackPressedDispatcher()
        private val savedState = SavedStateRegistryController.create(this)
        override val savedStateRegistry get() = savedState.savedStateRegistry

        fun restore(state: Bundle?) {
            savedState.performAttach()
            savedState.performRestore(state)
            lifecycle.currentState = Lifecycle.State.CREATED
        }

        fun destroy() {
            if (lifecycle.currentState.isAtLeast(Lifecycle.State.CREATED)) {
                lifecycle.currentState = Lifecycle.State.DESTROYED
            }
            viewModelStore.clear()
        }
    }
}

@Composable
private fun CarRecentsScreen(
    state: RecentsUiState,
    switchingTaskId: Int?,
    clearing: Boolean,
    statusMessage: String?,
    onSwitch: (RecentAppRow) -> Unit,
    onRefresh: () -> Unit,
    onClearAll: () -> Unit,
    onClose: () -> Unit,
    respectSystemInsets: Boolean = true,
) {
    BackHandler(onBack = onClose)
    var confirmClear by remember { mutableStateOf(false) }
    LaunchedEffect(confirmClear) {
        if (confirmClear) {
            delay(2_400)
            confirmClear = false
        }
    }
    LaunchedEffect(state, clearing) {
        if (state !is RecentsUiState.Ready || state.rows.isEmpty() || clearing) confirmClear = false
    }

    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(listOf(PanelBgTop, PanelBgBottom)))) {
        // 轻量单层装饰光晕，不使用模糊/实时截图，避免额外 GPU 开销。
        Box(
            Modifier.align(Alignment.TopEnd).size(420.dp)
                .background(
                    Brush.radialGradient(listOf(PanelAccent.copy(alpha = 0.10f), Color.Transparent)),
                    CircleShape,
                ),
        )
        val columnModifier = if (respectSystemInsets) {
            Modifier.fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 26.dp, vertical = 18.dp)
        } else {
            Modifier.fillMaxSize().padding(horizontal = 26.dp, vertical = 18.dp)
        }
        Column(columnModifier) {
            val rowCount = (state as? RecentsUiState.Ready)?.rows?.size
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(46.dp).clip(RoundedCornerShape(15.dp))
                        .background(PanelAccent.copy(alpha = 0.14f))
                        .border(1.dp, PanelAccent.copy(alpha = 0.34f), RoundedCornerShape(15.dp)),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Apps, null, tint = PanelAccent, modifier = Modifier.size(26.dp))
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = stringResource(R.string.car_recents_title),
                        color = PanelInk,
                        fontSize = 24.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = when {
                            clearing -> stringResource(R.string.car_recents_clear_progress)
                            rowCount != null -> stringResource(R.string.car_recents_count, rowCount)
                            state is RecentsUiState.Error -> stringResource(R.string.car_recents_error_title)
                            else -> stringResource(R.string.car_recents_loading)
                        },
                        color = PanelInkDim,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                PanelPillButton(
                    text = stringResource(R.string.car_recents_refresh),
                    icon = Icons.Rounded.Refresh,
                    accent = false,
                    enabled = !clearing && switchingTaskId == null,
                    loading = false,
                    onClick = { confirmClear = false; onRefresh() },
                )
                Spacer(Modifier.width(10.dp))
                PanelPillButton(
                    text = stringResource(
                        if (confirmClear) R.string.car_recents_clear_confirm else R.string.car_recents_clear_all,
                    ),
                    icon = Icons.Rounded.DeleteSweep,
                    accent = confirmClear,
                    enabled = rowCount != null && rowCount > 0 && !clearing && switchingTaskId == null,
                    loading = clearing,
                    onClick = {
                        if (confirmClear) {
                            confirmClear = false
                            onClearAll()
                        } else {
                            confirmClear = true
                        }
                    },
                )
                Spacer(Modifier.width(10.dp))
                PanelPillButton(
                    text = stringResource(R.string.car_recents_done),
                    icon = Icons.AutoMirrored.Rounded.ArrowBack,
                    accent = true,
                    enabled = !clearing,
                    loading = false,
                    onClick = onClose,
                )
            }
            Spacer(Modifier.height(16.dp))
            Box(Modifier.weight(1f).fillMaxWidth()) {
                when (state) {
                    RecentsUiState.Loading -> PanelStateMessage(
                        title = stringResource(R.string.car_recents_loading),
                        detail = null,
                        loading = true,
                        actionText = null,
                        onAction = null,
                    )
                    is RecentsUiState.Error -> PanelStateMessage(
                        title = stringResource(R.string.car_recents_error_title),
                        detail = state.message,
                        loading = false,
                        actionText = stringResource(R.string.car_recents_retry),
                        onAction = onRefresh,
                    )
                    is RecentsUiState.Ready -> if (state.rows.isEmpty()) {
                        PanelStateMessage(
                            title = stringResource(R.string.car_recents_empty_title),
                            detail = stringResource(R.string.car_recents_empty_hint),
                            loading = false,
                            actionText = stringResource(R.string.car_recents_refresh),
                            onAction = onRefresh,
                        )
                    } else {
                        BoxWithConstraints(Modifier.fillMaxSize()) {
                            val columns = when {
                                maxWidth >= 820.dp -> 3
                                maxWidth >= 540.dp -> 2
                                else -> 1
                            }
                            LazyVerticalGrid(
                                columns = GridCells.Fixed(columns),
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(bottom = 4.dp),
                                horizontalArrangement = Arrangement.spacedBy(14.dp),
                                verticalArrangement = Arrangement.spacedBy(14.dp),
                            ) {
                                itemsIndexed(state.rows, key = { _, row -> row.task.taskId }) { index, row ->
                                    RecentTaskCard(
                                        row = row,
                                        isMostRecent = index == 0,
                                        switching = switchingTaskId == row.task.taskId,
                                        enabled = switchingTaskId == null && !clearing,
                                        onClick = { onSwitch(row) },
                                    )
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center) {
                Text(
                    text = statusMessage ?: stringResource(R.string.car_recents_footer),
                    color = if (statusMessage != null) PanelAccent else PanelInkFaint,
                    fontSize = 11.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun PanelStateMessage(
    title: String,
    detail: String?,
    loading: Boolean,
    actionText: String?,
    onAction: (() -> Unit)?,
) {
    Column(
        Modifier.fillMaxSize(),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        if (loading) {
            CircularProgressIndicator(color = PanelAccent, strokeWidth = 3.dp, modifier = Modifier.size(38.dp))
        } else {
            Box(
                Modifier.size(66.dp).clip(RoundedCornerShape(22.dp))
                    .background(CardFill).border(1.dp, CardBorder, RoundedCornerShape(22.dp)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.Apps, null, tint = PanelInkFaint, modifier = Modifier.size(34.dp))
            }
        }
        Spacer(Modifier.height(16.dp))
        Text(title, color = PanelInk, fontSize = 19.sp, fontWeight = FontWeight.SemiBold)
        if (!detail.isNullOrBlank()) {
            Spacer(Modifier.height(6.dp))
            Text(detail, color = PanelInkDim, fontSize = 13.sp)
        }
        if (actionText != null && onAction != null) {
            Spacer(Modifier.height(18.dp))
            PanelPillButton(
                text = actionText,
                icon = Icons.Rounded.Refresh,
                accent = true,
                enabled = true,
                loading = false,
                onClick = onAction,
            )
        }
    }
}

@Composable
private fun RecentTaskCard(
    row: RecentAppRow,
    isMostRecent: Boolean,
    switching: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val active = pressed && enabled
    val scale by animateFloatAsState(
        targetValue = if (active) 0.975f else 1f,
        animationSpec = tween(durationMillis = 80),
        label = "recents-card-scale",
    )
    val border by animateColorAsState(
        targetValue = if (active) CardBorderPressed else CardBorder,
        animationSpec = tween(durationMillis = 80),
        label = "recents-card-border",
    )
    val fill by animateColorAsState(
        targetValue = if (active) CardFillPressed else CardFill,
        animationSpec = tween(durationMillis = 80),
        label = "recents-card-fill",
    )
    Box(
        Modifier.height(136.dp).fillMaxWidth()
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(CardShape)
            .background(fill)
            .border(if (active) 1.6.dp else 1.dp, border, CardShape)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                enabled = enabled && !switching,
                role = androidx.compose.ui.semantics.Role.Button,
                onClick = onClick,
            ),
    ) {
        row.icon?.let { icon ->
            Image(
                bitmap = icon,
                contentDescription = null,
                contentScale = ContentScale.Fit,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = 8.dp)
                    .size(96.dp).alpha(0.11f),
            )
        }
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                AppIconBadge(row, 52.dp)
                Spacer(Modifier.width(13.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        text = row.label,
                        color = PanelInk,
                        fontSize = 17.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        text = stringResource(
                            if (isMostRecent) R.string.car_recents_recent else R.string.car_recents_running,
                        ),
                        color = if (isMostRecent) PanelAccent else PanelInkDim,
                        fontSize = 11.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                if (switching) {
                    CircularProgressIndicator(
                        color = PanelAccent,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(22.dp),
                    )
                } else {
                    Icon(
                        imageVector = Icons.Rounded.ChevronRight,
                        contentDescription = null,
                        tint = if (active) PanelAccent else PanelInkFaint,
                        modifier = Modifier.size(22.dp),
                    )
                }
            }
            Spacer(Modifier.weight(1f))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(7.dp).clip(CircleShape)
                        .background(if (isMostRecent) PanelAccent else PanelGreen),
                )
                Spacer(Modifier.width(7.dp))
                Text(
                    text = stringResource(
                        if (isMostRecent) R.string.car_recents_hint_recent else R.string.car_recents_hint_running,
                    ),
                    color = PanelInkFaint,
                    fontSize = 11.sp,
                    maxLines = 1,
                )
            }
        }
    }
}

@Composable
private fun AppIconBadge(row: RecentAppRow, size: Dp) {
    val shape = RoundedCornerShape(size * 0.29f)
    if (row.icon != null) {
        Image(
            bitmap = row.icon,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.size(size).clip(shape),
        )
    } else {
        Box(
            Modifier.size(size).clip(shape).background(row.avatarColor),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = row.label.trim().take(1).uppercase().ifEmpty { "?" },
                color = Color.White,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun PanelPillButton(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    accent: Boolean,
    enabled: Boolean,
    loading: Boolean,
    onClick: () -> Unit,
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val active = pressed && enabled
    val shape = PillShape
    val background by animateColorAsState(
        targetValue = when {
            accent && enabled -> if (active) PanelAccent.copy(alpha = 0.82f) else PanelAccent
            enabled -> if (active) CardFillPressed else CardFill
            else -> CardFill.copy(alpha = 0.55f)
        },
        animationSpec = tween(80),
        label = "recents-pill-bg",
    )
    val foreground = when {
        !enabled -> PanelInkFaint.copy(alpha = 0.65f)
        accent -> PanelAccentInk
        else -> if (active) PanelInk else PanelInkDim
    }
    val scale by animateFloatAsState(
        targetValue = if (active) 0.95f else 1f,
        animationSpec = tween(80),
        label = "recents-pill-scale",
    )
    Row(
        Modifier.graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(shape)
            .background(background)
            .border(1.dp, if (accent && enabled) PanelAccent else CardBorder, shape)
            .clickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                enabled = enabled,
                role = androidx.compose.ui.semantics.Role.Button,
                onClick = onClick,
            )
            .padding(horizontal = 15.dp, vertical = 11.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (loading) {
            CircularProgressIndicator(
                color = foreground,
                strokeWidth = 2.dp,
                modifier = Modifier.size(16.dp),
            )
        } else {
            Icon(icon, null, tint = foreground, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(6.dp))
        Text(text, color = foreground, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}