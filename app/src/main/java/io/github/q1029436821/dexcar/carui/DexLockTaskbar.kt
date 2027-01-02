package io.github.q1029436821.dexcar.carui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.spike.SpikeShell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 底部任务栏里一个可点击的运行应用条目（缩略信息，不含视图引用）。 */
internal data class DexLockTaskbarItem(
    val task: DexWindowControl.DeckTask,
    val label: String,
    val icon: Bitmap?,
    val avatarColor: Int,
) {
    val packageName: String get() = task.packageName
}

/**
 * 手机锁屏保活期间，在 DeX 虚拟屏底部补一条任务栏（三键导航 + 运行中应用图标）。
 *
 * 三星在锁屏保活时会把 DeX 原生任务栏一起隐藏；车机是封闭接收端，无法在车机侧叠加 UI，
 * 因此画在手机虚拟屏里、随视频流一起编码（0.3.0.37 起不再补顶部状态栏）。
 * - 不再创建任何 Window/Presentation：One UI 9 锁屏时 WMS 会把非系统悬浮窗（甚至带
 *   FLAG_SHOW_WHEN_LOCKED）和 DeX 原生任务栏一起隐藏，shell 进程又因没有
 *   ApplicationSharedMemory 建不了窗口。现在把整条任务栏画成位图，直接交给
 *   [DexWallpaperCompositor] 叠在虚拟屏输出画面的最底部，随视频流一起编码，
 *   不受锁屏窗口策略影响，也无需悬浮窗权限。
 * - 只读展示 + 由宿主 [CarUiCaster] 的 `taskbarTap` 分发点击，窗口本身 NOT_TOUCHABLE，
 *   不抢焦点、不影响安全锁屏，也不修改系统任务栏。
 * - 只要手机处于锁屏/息屏/设备锁定就显示，解锁稳定后才收起交还原生 DeX 任务栏。
 * - 高度严格使用会话实测的 `dexTaskbarHeight`（px），不能用 56dp 估算，避免遮挡应用内容。
 * - 锁屏常驻期间不再每 2 秒跑一次重型 dumpsys：12 秒低频轮询 + 点击/锁屏状态变化时主动刷新。
 */
internal object DexLockTaskbar {
    private const val RETRY_MIN_MS = 2_000L
    private const val RETRY_MAX_MS = 30_000L
    private const val REFRESH_PERIOD_MS = 12_000L

    private val main = Handler(Looper.getMainLooper())
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var appContext: Context? = null
    @Volatile private var desiredDisplayId = -1
    @Volatile private var desiredHeightPx = 56
    @Volatile private var shownDisplayId = -1
    @Volatile private var shownHeightPx = 0
    @Volatile private var overlayShown = false
    @Volatile private var reconciling = false
    private var refreshJob: Job? = null
    private var retryScheduled = false
    private var retryDelayMs = RETRY_MIN_MS
    private var lastFailureLogAt = 0L
    private var lastError: String? = null

    private data class Snapshot(
        val displayId: Int,
        val heightPx: Int,
        val items: List<DexLockTaskbarItem>,
        val activePackage: String?,
    )

    @Volatile private var snapshot = Snapshot(-1, 0, emptyList(), null)
    // 最近一次成功读到的非空应用列表：锁屏瞬间 recentTasks 偶发返回空时继续显示，
    // 避免补位栏退化成只有三键的空栏；hide 只清当前展示，不清这份快照。
    private var lastGoodDisplayId = -1
    private var lastGoodItems: List<DexLockTaskbarItem> = emptyList()
    private var lastGoodActive: String? = null

    /** 当前是否由锁屏补位任务栏接管该副屏底部区域（含三键与图标）。 */
    fun isActiveFor(displayId: Int): Boolean = displayId > 0 && desiredDisplayId == displayId

    /**
     * 锁屏补位任务栏可见性由 [DexLockTaskbarPolicy] 独立计算；高度变化（重建会话/分辨率切换）时也会重新挂载。
     */
    fun sync(app: Context, displayId: Int, visible: Boolean, heightPx: Int) {
        val appCtx = app.applicationContext ?: app
        appContext = appCtx
        val want = if (visible && displayId > 0) displayId else -1
        val height = heightPx.coerceIn(36, 160)
        if (want == desiredDisplayId && height == desiredHeightPx) {
            if (want <= 0) return
            if (overlayShown || reconciling || retryScheduled) return
        }
        desiredDisplayId = want
        desiredHeightPx = height
        if (want > 0) {
            prewarm(appCtx)
        }
        main.post { reconcile(appCtx) }
    }

    fun prewarm(app: Context) {
        val appCtx = app.applicationContext ?: app
        appContext = appCtx
        io.launch {
            val commonPackages = listOf(
                "com.tencent.mm",
                "com.autonavi.minimap",
                "com.android.settings",
                "com.samsung.android.dialer",
                "com.samsung.android.messaging"
            )
            for (pkg in commonPackages) {
                runCatching { DexLockTaskbarVisuals.get(appCtx, pkg) }
            }
        }
    }

    /**
     * 首次上锁、尚无上次成功快照时的即时占位项：只查已安装包并复用内存图标缓存（不触碰
     * PackageManager 加载图标），保证主线程 reconcile 能在毫秒级画出任务栏，不再空白 ~1.8s。
     * 真实 recentTasks 刷新完成后会立即替换这些 taskId=-1 的占位项。
     */
    private fun getOrCreateFallbackItems(app: Context): List<DexLockTaskbarItem> {
        val candidates = listOf(
            "com.tencent.mm" to "微信",
            "com.autonavi.minimap" to "高德地图",
            "com.android.settings" to "设置",
            "com.samsung.android.dialer" to "电话",
        )
        val pm = app.applicationContext?.packageManager ?: app.packageManager
        val out = ArrayList<DexLockTaskbarItem>(candidates.size)
        for ((pkg, fallbackLabel) in candidates) {
            if (out.size >= DexLockTaskbarLayout.MAX_VISIBLE_ICONS) break
            val installed = runCatching { pm.getApplicationInfo(pkg, 0) }.isSuccess
            if (!installed) continue
            val cached = DexLockTaskbarVisuals.peek(pkg)
            out += DexLockTaskbarItem(
                task = DexWindowControl.DeckTask(taskId = -1, packageName = pkg, right = 0, bottom = 0),
                label = cached?.label?.takeIf { it.isNotBlank() } ?: fallbackLabel,
                icon = cached?.icon,
                avatarColor = DexLockTaskbarVisuals.avatarColorOf(pkg),
            )
        }
        return out
    }

    fun hide() {
        if (desiredDisplayId == -1 && !overlayShown && !retryScheduled && !reconciling) return
        desiredDisplayId = -1
        main.post {
            // 若期间已重新上锁（desiredDisplayId 被 sync 设回正数），这里不能误收刚恢复的任务栏。
            if (desiredDisplayId <= 0) {
                retryScheduled = false
                retryDelayMs = RETRY_MIN_MS
                reconciling = false
                dismiss()
            }
        }
    }

    /** 点击图标时立即给出视觉反馈（窗口本身不可触摸，由宿主转发坐标）。 */
    fun flashTap(displayId: Int, x: Int) {
        if (!isActiveFor(displayId)) return
        main.post {
            if (shownDisplayId == displayId && overlayShown) {
                flashBar(x)
            }
        }
    }

    /** 命中当前显示的应用图标；三键区域或空白区域返回 null。 */
    fun itemAt(displayId: Int, x: Int, screenWidthPx: Int): DexLockTaskbarItem? {
        val snap = snapshot
        if (snap.displayId != displayId || snap.items.isEmpty()) return null
        val index = DexLockTaskbarLayout.itemIndexAt(
            x = x,
            screenWidthPx = screenWidthPx,
            barHeightPx = snap.heightPx,
            itemCount = snap.items.size,
        ) ?: return null
        return snap.items.getOrNull(index)
    }

    /** 右侧“所有应用”按钮命中：任务栏显示中才有效。 */
    fun isAppsButtonAt(displayId: Int, x: Int, screenWidthPx: Int): Boolean {
        if (!isActiveFor(displayId) || !overlayShown || shownDisplayId != displayId) return false
        return DexLockTaskbarLayout.isAppsButtonAt(x, screenWidthPx, shownHeightPx)
    }

    /** 应用抽屉开关后只重画任务栏高亮，不重建位图尺寸。 */
    fun notifyDrawerChanged(displayId: Int) {
        if (displayId <= 0 || displayId != shownDisplayId) return
        main.post { if (overlayShown) requestBarRender(-1) }
    }

    /** 图标点击后先乐观高亮，避免等下一次 dumpsys 才有反馈；随后由刷新校准。 */
    fun setActiveOptimistic(displayId: Int, packageName: String) {
        if (!isActiveFor(displayId)) return
        main.post {
            if (shownDisplayId != displayId || !overlayShown) return@post
            val current = snapshot
            if (current.displayId != displayId || current.activePackage == packageName) return@post
            val next = current.copy(activePackage = packageName)
            snapshot = next
            submitAsync(next.items, packageName)
        }
    }

    /** 请求立即回读任务列表（图标切换后无需等轮询）。 */
    fun requestRefresh() {
        refreshRequests.trySend(Unit)
    }

    private fun submitAsync(items: List<DexLockTaskbarItem>, activePackage: String?) {
        // 空列表也要重绘：最后一个应用关闭后必须把旧图标从合成器叠加层里清掉，
        // 只留下三键导航，不能把上一轮的应用图标一直留在画面上。
        if (!overlayShown || shownDisplayId <= 0) return
        requestBarRender(-1)
    }

    /** 把当前快照画成整条任务栏位图，交给合成器贴到输出画面底部；可在任意线程调用。 */
    private fun requestBarRender(pressedAt: Int = -1) {
        val app = appContext ?: return
        main.post {
            if (!overlayShown) return@post
            val comp = DexWallpaperCompositor.active ?: return@post
            val snap = snapshot
            if (snap.displayId != shownDisplayId || snap.heightPx != shownHeightPx) return@post
            val w = comp.viewportWidth
            val h = shownHeightPx
            if (w <= 0 || h <= 0) return@post
            val bitmap = runCatching {
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                val entries = snap.items.map { item ->
                    DexLockTaskbarBarEntry(item.packageName, item.label, item.icon, item.avatarColor)
                }
                val view = DexLockTaskbarBarView(app, h)
                view.drawSnapshot(
                    Canvas(bmp), w, h, entries, snap.activePackage, pressedAt,
                    drawerOpen = DexLockAppDrawer.isOpenFor(shownDisplayId),
                )
                bmp
            }.getOrElse {
                DexCarRepo.log("CARUI: lock_taskbar render failed ${it.javaClass.simpleName}: ${it.message}")
                null
            } ?: return@post
            comp.setLockBarBitmap(bitmap, h)
        }
    }

    private fun flashBar(x: Int) {
        requestBarRender(x)
        main.postDelayed({ if (overlayShown) requestBarRender(-1) }, 170L)
    }

    private fun reconcile(app: Context) {
        val want = desiredDisplayId
        if (want <= 0) {
            dismiss()
            return
        }
        val wantH = desiredHeightPx
        if (overlayShown && shownDisplayId == want && shownHeightPx == wantH) return
        if (reconciling) return
        reconciling = true
        dismissState()
        val comp = DexWallpaperCompositor.active
        if (comp == null) {
            reconciling = false
            val now = SystemClock.elapsedRealtime()
            if (now - lastFailureLogAt >= 10_000L) {
                lastFailureLogAt = now
                DexCarRepo.log("CARUI: lock_taskbar show failed display=$want compositor unavailable")
            }
            scheduleRetry(app, want)
            return
        }
        overlayShown = true
        shownDisplayId = want
        shownHeightPx = wantH
        reconciling = false
        lastError = null
        retryDelayMs = RETRY_MIN_MS
        val cached = if (lastGoodDisplayId == want) lastGoodItems else getOrCreateFallbackItems(app)
        val cachedActive = if (lastGoodDisplayId == want) lastGoodActive else cached.firstOrNull()?.packageName
        snapshot = Snapshot(want, wantH, cached, cachedActive)
        requestBarRender(-1)
        val cachedItemsCount = cached.size
        DexCarRepo.log(
            "CARUI: lock_taskbar show display=$want height=$wantH " +
                "cachedItems=$cachedItemsCount via=compositor viewport=${comp.viewportWidth}x${comp.viewportHeight}",
        )
        startRefresh(app, want, wantH)
    }

    private fun scheduleRetry(app: Context, displayId: Int) {
        if (retryScheduled) return
        retryScheduled = true
        val delayMs = retryDelayMs.coerceIn(RETRY_MIN_MS, RETRY_MAX_MS)
        retryDelayMs = (delayMs * 2).coerceAtMost(RETRY_MAX_MS)
        main.postDelayed({
            retryScheduled = false
            if (desiredDisplayId == displayId) reconcile(app.applicationContext ?: app)
        }, delayMs)
    }

    /** 只清本地展示状态并撤掉补位栏叠加层；必须在主线程调用。 */
    private fun dismissState() {
        refreshJob?.cancel()
        refreshJob = null
        overlayShown = false
        shownDisplayId = -1
        shownHeightPx = 0
        snapshot = Snapshot(-1, 0, emptyList(), null)
    }

    /** 必须在主线程调用。 */
    private fun dismiss() {
        val wasShown = overlayShown
        val hideDisplay = shownDisplayId
        dismissState()
        if (hideDisplay > 0) DexLockAppDrawer.closeForDisplay(hideDisplay, "lock_bar_dismiss")
        runCatching { DexWallpaperCompositor.active?.setLockBarBitmap(null, 0) }
        if (wasShown) DexCarRepo.log("CARUI: lock_taskbar hide")
    }

    private fun startRefresh(app: Context, displayId: Int, heightPx: Int) {
        refreshJob?.cancel()
        while (refreshRequests.tryReceive().isSuccess) Unit
        refreshJob = io.launch {
            val currentJob = currentCoroutineContext()[Job]
            val cachedAtStart = snapshot.items.size
            var firstLoad = true
            var emptyAttempts = 0
            while (isActive) {
                val startedAt = SystemClock.uptimeMillis()
                val recentStartedAt = SystemClock.uptimeMillis()
                val tasks = try {
                    DexWindowControl.recentTasks(displayId)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    emptyList()
                }
                val recentMs = SystemClock.uptimeMillis() - recentStartedAt
                if (!isActive) break

                val iconStartedAt = SystemClock.uptimeMillis()
                val limitedTasks = tasks.take(DexLockTaskbarLayout.MAX_VISIBLE_ICONS)
                val items = withContext(Dispatchers.IO) {
                    limitedTasks.map { task ->
                        async {
                            val visual = runCatching { DexLockTaskbarVisuals.get(app, task.packageName) }
                                .getOrElse { DexLockTaskbarVisual(task.packageName.substringAfterLast('.'), null) }
                            DexLockTaskbarItem(
                                task = task,
                                label = visual.label,
                                icon = visual.icon,
                                avatarColor = DexLockTaskbarVisuals.avatarColorOf(task.packageName),
                            )
                        }
                    }.awaitAll()
                }
                val iconMs = SystemClock.uptimeMillis() - iconStartedAt
                val totalMs = SystemClock.uptimeMillis() - startedAt
                val active = items.firstOrNull()?.packageName
                val costMs = totalMs
                var shownCount = items.size
                var shownActive = active
                var fallbackSnapshot = false
                var fallbackAvailable = false
                val refreshed = withContext(Dispatchers.Main.immediate) {
                    if (refreshJob !== currentJob || !overlayShown || shownDisplayId != displayId) {
                        return@withContext false
                    }
                    val keepFallback = firstLoad
                    val currentFallbackItems = snapshot.items.takeIf { snapshot.displayId == displayId }.orEmpty()
                    val currentFallbackActive = snapshot.activePackage.takeIf { snapshot.displayId == displayId }
                    val cached = if (keepFallback) {
                        if (lastGoodDisplayId == displayId) lastGoodItems else currentFallbackItems
                    } else emptyList()
                    val cachedActive = if (keepFallback) {
                        if (lastGoodDisplayId == displayId) lastGoodActive else currentFallbackActive
                    } else null
                    if (items.isNotEmpty()) {
                        lastGoodDisplayId = displayId
                        lastGoodItems = items
                        lastGoodActive = active
                    } else if (!keepFallback) {
                        // 首次加载稳定后不再兜底旧快照：最后一个应用被关闭/移除后，
                        // 必须把旧图标清掉，避免任务已不存在但补位栏还挂着它的图标。
                        lastGoodDisplayId = -1
                        lastGoodItems = emptyList()
                        lastGoodActive = null
                    }
                    val displayItems = if (items.isNotEmpty()) items else cached
                    val displayActive = if (items.isNotEmpty()) active else cachedActive
                    fallbackSnapshot = items.isEmpty() && cached.isNotEmpty()
                    fallbackAvailable = cached.isNotEmpty()
                    shownCount = displayItems.size
                    shownActive = displayActive
                    val next = Snapshot(displayId, heightPx, displayItems, displayActive)
                    snapshot = next
                    true
                }
                if (refreshed) {
                    submitAsync(
                        snapshot.items.takeIf { snapshot.displayId == displayId }.orEmpty(),
                        snapshot.activePackage,
                    )
                }
                if (firstLoad && refreshed) {
                    emptyAttempts++
                    // 锁屏瞬间任务列表可能还没稳定（首读经常 items=0），若立刻转入 12 秒周期，
                    // 用户会看到一条只有三键、没有应用图标的“空任务栏”。空列表时 600ms 快速重试。
                    if (items.isNotEmpty() || emptyAttempts >= 4) {
                        firstLoad = false
                        DexCarRepo.log(
                            "CARUI: lock_taskbar loaded display=$displayId items=$shownCount " +
                                "active=${shownActive ?: "none"} rawItems=${items.size} recentMs=$recentMs iconMs=$iconMs totalMs=$totalMs cachedItems=$cachedAtStart " +
                                "fallback=${if (fallbackSnapshot) "snapshot" else "none"} " +
                                "fallbackAvailable=$fallbackAvailable costMs=$costMs attempts=$emptyAttempts",
                        )
                    }
                }
                val waitMs = if (firstLoad && items.isEmpty()) 600L else REFRESH_PERIOD_MS
                withTimeoutOrNull(waitMs) { refreshRequests.receive() }
            }
        }
    }
}