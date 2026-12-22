package io.github.q1029436821.dexcar.carui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.display.DisplayManager
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.lifecycle.lifecycleScope
import io.github.q1029436821.dexcar.R
import io.github.q1029436821.dexcar.session.DexCarRepo
import java.lang.ref.WeakReference
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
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
 * 面板 Activity 和投屏宿主同进程，用弱引用避免泄漏；所有方法都可在 IO 线程调用，
 * Activity 操作统一 post 到主线程。
 */
internal object CarRecentsPanel {
    @Volatile
    private var ref: WeakReference<CarRecentsActivity>? = null

    @Volatile
    private var displayId: Int = -1

    /** 打开面板前是否停在桌面；从桌面打开又原样关闭时，可立刻恢复桌面鼠标语义，不用等回读。 */
    @Volatile
    private var desktopBeforeOpen: Boolean = false

    /** 正在切换到某个应用任务：此时关闭面板后底层不是桌面，不能提前恢复桌面语义。 */
    @Volatile
    private var switchingAway: Boolean = false

    /** 显式关闭代数：每次真正关闭面板（close / onClosed）时递增，避免 promote 协程在冷启动未 onOpened 时误判。 */
    @Volatile
    var closeGeneration: Long = 0L
        private set

    fun noteBeforeOpen(wasDesktop: Boolean) {
        desktopBeforeOpen = wasDesktop
        switchingAway = false
    }

    fun markSwitchingAway() {
        switchingAway = true
    }

    fun cancelSwitchingAway() {
        switchingAway = false
    }

    fun onOpened(activity: CarRecentsActivity, displayId: Int) {
        ref = WeakReference(activity)
        this.displayId = displayId
        // 面板出现后立即退出桌面鼠标语义，让触摸原样送到面板，避免首屏前几百毫秒被当作桌面点击。
        DexDisplayState.setOverlays(false, false)
        DexDisplayState.markRecentsClosed()
        DexDisplayState.setDesktopVisible(false)
    }

    /** @return true 表示面板是原样关闭回桌面，调用方可立即恢复 desktopVisible。 */
    fun onClosed(activity: CarRecentsActivity): Boolean {
        val current = ref?.get()
        var restoreDesktop = false
        if (current === activity) {
            restoreDesktop = desktopBeforeOpen && !switchingAway
            closeGeneration++
            ref = null
            displayId = -1
            switchingAway = false
        }
        return restoreDesktop
    }

    fun isOpen(target: Int): Boolean {
        if (displayId != target) return false
        val activity = ref?.get() ?: return false
        return !activity.isFinishing && !activity.isDestroyed
    }

    /** 请求收起面板（非阻塞）。 */
    fun close(target: Int): Boolean {
        if (!isOpen(target)) return false
        closeGeneration++
        val activity = ref?.get() ?: return false
        activity.runOnUiThread {
            if (!activity.isFinishing && !activity.isDestroyed) activity.finishAndRemoveTask()
        }
        return true
    }

    /** 请求收起并等待面板真正离开，供任务栏三键 / 兜底逻辑使用。 */
    suspend fun closeAndAwait(target: Int, timeoutMs: Long = 900L): Boolean {
        if (!isOpen(target)) return true
        close(target)
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            delay(30)
            if (!isOpen(target)) return true
        }
        // 极端兜底：Activity.finish 没有在窗口时间内离场时，移除本面板任务。
        val dump = runCatching { io.github.q1029436821.dexcar.shizuku.ShizukuTools.exec(
            DexWindowControl.TASK_DUMP_COMMAND, 2_000,
        ).out }.getOrDefault("")
        val ownId = findOwnRecentsTaskId(dump, target)
        if (ownId > 0) {
            runCatching { io.github.q1029436821.dexcar.shizuku.ShizukuTools.exec("am stack remove $ownId", 3_000) }
        }
        delay(120)
        return !isOpen(target)
    }

    /** 顶层任务是否就是本应用的多任务面板（用于检查/提升面板到全屏应用前方）。 */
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
 * 运行在 DeX 副屏上的自建最近任务面板。
 * 不依赖三星 Quickstep RecentsActivity（它在自建虚显上只显示“N 个正在运行的应用程序”空壳），
 * 直接从任务栈读取应用任务，用图标 + 名称卡片展示并支持点击切换 / 清理 / 刷新。
 */
class CarRecentsActivity : ComponentActivity() {
    private var expectedDisplayId = -1
    private var displayListener: DisplayManager.DisplayListener? = null
    private var uiState by mutableStateOf<RecentsUiState>(RecentsUiState.Loading)
    private var switchingTaskId by mutableStateOf<Int?>(null)
    private var clearing by mutableStateOf(false)
    private var statusMessage by mutableStateOf<String?>(null)
    private var loadJob: Job? = null
    private var statusJob: Job? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val id = display?.displayId ?: 0
        // 绝不能落到手机主屏（那会挡住正在使用手机的用户），只接受 DexCar 本次投屏副屏。
        if (id <= 0 || id != CarUiCaster.currentDisplayId || !CarUiCaster.running) {
            DexCarRepo.log("DEX: recents panel rejected display=$id current=${CarUiCaster.currentDisplayId} running=${CarUiCaster.running}")
            finishAndRemoveTask()
            return
        }
        expectedDisplayId = id
        setShowWhenLocked(true)
        registerDisplayRemoval(id)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        @Suppress("DEPRECATION")
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        @Suppress("DEPRECATION")
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        CarRecentsPanel.onOpened(this, id)
        DexCarRepo.log("DEX: recents panel opened display=$id size=${resources.displayMetrics.widthPixels}x${resources.displayMetrics.heightPixels} density=${resources.displayMetrics.densityDpi}")
        setContent {
            CarRecentsScreen(
                state = uiState,
                switchingTaskId = switchingTaskId,
                clearing = clearing,
                statusMessage = statusMessage,
                onSwitch = ::switchTo,
                onRefresh = ::reload,
                onClearAll = ::clearAll,
                onClose = { finishPanel("button") },
            )
        }
        reload()
    }

    private fun registerDisplayRemoval(id: Int) {
        val manager = getSystemService(DisplayManager::class.java) ?: return
        val listener = object : DisplayManager.DisplayListener {
            override fun onDisplayAdded(displayId: Int) = Unit
            override fun onDisplayChanged(displayId: Int) = Unit
            override fun onDisplayRemoved(displayId: Int) {
                if (displayId == id) runOnUiThread { finishPanel("display_removed") }
            }
        }
        runCatching { manager.registerDisplayListener(listener, null) }
        displayListener = listener
    }

    private fun checkProjectionDisplay() {
        if (isFinishing || isDestroyed) return
        val id = display?.displayId ?: 0
        if (id != expectedDisplayId || expectedDisplayId != CarUiCaster.currentDisplayId) {
            finishPanel("display_changed")
        }
    }

    override fun onResume() {
        super.onResume()
        checkProjectionDisplay()
    }

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        checkProjectionDisplay()
    }

    override fun onDestroy() {
        displayListener?.let { listener ->
            runCatching { getSystemService(DisplayManager::class.java)?.unregisterDisplayListener(listener) }
        }
        displayListener = null
        loadJob?.cancel()
        statusJob?.cancel()
        val id = expectedDisplayId
        val restoreDesktop = CarRecentsPanel.onClosed(this)
        if (restoreDesktop && id > 0 && id == CarUiCaster.currentDisplayId && CarUiCaster.running) {
            DexDisplayState.setDesktopVisible(true)
        }
        if (id > 0) CarUiCaster.onRecentsPanelClosed(id)
        DexCarRepo.log("DEX: recents panel destroyed display=$id")
        super.onDestroy()
    }

    private fun finishPanel(reason: String) {
        if (isFinishing || isDestroyed) return
        DexCarRepo.log("DEX: recents panel close reason=$reason display=$expectedDisplayId")
        finishAndRemoveTask()
    }

    private fun reload() {
        val id = expectedDisplayId
        if (id <= 0) return
        loadJob?.cancel()
        uiState = RecentsUiState.Loading
        loadJob = lifecycleScope.launch {
            val started = SystemClock.uptimeMillis()
            val tasks = withContext(Dispatchers.IO) {
                runCatching { DexWindowControl.recentTasks(id) }.getOrElse { emptyList() }
            }
            val rows = withContext(Dispatchers.IO) {
                tasks.map { task ->
                    val visual = RecentsVisualCache.get(applicationContext, task.packageName)
                    RecentAppRow(
                        task = task,
                        label = visual.label,
                        icon = visual.icon,
                        avatarColor = RecentsVisualCache.avatarColorOf(task.packageName),
                    )
                }
            }
            if (isFinishing || isDestroyed || expectedDisplayId != id) return@launch
            uiState = RecentsUiState.Ready(rows)
            DexCarRepo.log(
                "DEX: recents loaded display=$id count=${rows.size} " +
                    "tasks=${rows.joinToString(",") { "${it.task.taskId}:${it.task.packageName}" }.take(220)} " +
                    "costMs=${SystemClock.uptimeMillis() - started}",
            )
        }
    }

    private fun showStatus(message: String) {
        statusMessage = message
        statusJob?.cancel()
        statusJob = lifecycleScope.launch {
            delay(2_600)
            if (statusMessage == message) statusMessage = null
        }
    }

    private fun switchTo(row: RecentAppRow) {
        if (switchingTaskId != null || clearing) return
        val id = expectedDisplayId
        switchingTaskId = row.task.taskId
        val started = SystemClock.uptimeMillis()
        lifecycleScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { DexWindowControl.bringTaskToFront(row.task, id) }
                    .getOrElse { "exception:${it.javaClass.simpleName}:${it.message}" }
            }
            val cost = SystemClock.uptimeMillis() - started
            val ok = result.startsWith("task_focus") || result.startsWith("task_move_to_front") ||
                result.startsWith("am_start_reorder")
            DexCarRepo.log(
                "DEX: recents switch display=$id task=${row.task.taskId} pkg=${row.task.packageName} " +
                    "ok=$ok costMs=$cost result=$result",
            )
            if (ok) {
                // 目标任务已在最前；结束并移除本面板任务，不把面板留在最近任务里。
                CarRecentsPanel.markSwitchingAway()
                finishPanel("switch")
            } else {
                CarRecentsPanel.cancelSwitchingAway()
                switchingTaskId = null
                showStatus(getString(R.string.car_recents_switch_failed))
            }
        }
    }

    private fun clearAll() {
        val ready = uiState as? RecentsUiState.Ready ?: return
        if (clearing || switchingTaskId != null || ready.rows.isEmpty()) return
        val id = expectedDisplayId
        clearing = true
        val started = SystemClock.uptimeMillis()
        lifecycleScope.launch {
            val closed = withContext(Dispatchers.IO) {
                var count = 0
                for (row in ready.rows) {
                    if (runCatching { DexWindowControl.removeTask(row.task.taskId) }.getOrDefault(false)) count++
                }
                count
            }
            DexCarRepo.log(
                "DEX: recents clear-all display=$id closed=$closed/${ready.rows.size} " +
                    "costMs=${SystemClock.uptimeMillis() - started}",
            )
            clearing = false
            if (isFinishing || isDestroyed) return@launch
            reload()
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
        Column(
            Modifier.fillMaxSize()
                .windowInsetsPadding(WindowInsets.statusBars)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 26.dp, vertical = 18.dp),
        ) {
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