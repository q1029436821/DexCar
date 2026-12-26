package io.github.q1029436821.dexcar.carui

import android.app.Presentation
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import io.github.q1029436821.dexcar.session.DexCarRepo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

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
 * - 只读展示 + 由宿主 [CarUiCaster] 的 `taskbarTap` 分发点击，窗口本身 NOT_TOUCHABLE，
 *   不抢焦点、不影响安全锁屏，也不修改系统任务栏。
 * - 只要手机处于锁屏/息屏/设备锁定就显示，解锁稳定后才收起交还原生 DeX 任务栏。
 * - 高度严格使用会话实测的 `dexTaskbarHeight`（px），不能用 56dp 估算，避免遮挡应用内容。
 * - 锁屏常驻期间不再每 2 秒跑一次重型 dumpsys（实测每次 300~700ms，是锁屏发热来源之一）：
 *   改为 12 秒低频轮询 + 点击/锁屏状态变化时主动刷新。
 */
internal object DexLockTaskbar {
    private const val RETRY_DELAY_MS = 1_500L
    private const val REFRESH_PERIOD_MS = 12_000L

    private val main = Handler(Looper.getMainLooper())
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val refreshRequests = Channel<Unit>(Channel.CONFLATED)

    @Volatile private var desiredDisplayId = -1
    @Volatile private var desiredHeightPx = 56
    private var shownDisplayId = -1
    private var shownHeightPx = 0
    private var presentation: LockTaskbarPresentation? = null
    private var refreshJob: Job? = null
    private var retryScheduled = false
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
        val want = if (visible && displayId > 0) displayId else -1
        val height = heightPx.coerceIn(36, 160)
        if (want == desiredDisplayId && height == desiredHeightPx) {
            if (want <= 0) return
            if (presentation?.isShowing == true || retryScheduled) return
        }
        desiredDisplayId = want
        desiredHeightPx = height
        main.post { reconcile(app.applicationContext) }
    }

    fun hide() {
        if (desiredDisplayId == -1 && presentation == null && !retryScheduled) return
        desiredDisplayId = -1
        main.post {
            // 若期间已重新上锁（desiredDisplayId 被 sync 设回正数），这里不能误收刚恢复的任务栏。
            if (desiredDisplayId <= 0) {
                retryScheduled = false
                dismiss()
            }
        }
    }

    /** 点击图标时立即给出视觉反馈（窗口本身不可触摸，由宿主转发坐标）。 */
    fun flashTap(displayId: Int, x: Int) {
        if (!isActiveFor(displayId)) return
        main.post {
            if (shownDisplayId == displayId) presentation?.flashTap(x)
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

    /** 图标点击后先乐观高亮，避免等下一次 dumpsys 才有反馈；随后由刷新校准。 */
    fun setActiveOptimistic(displayId: Int, packageName: String) {
        if (!isActiveFor(displayId)) return
        main.post {
            if (shownDisplayId != displayId) return@post
            val current = snapshot
            if (current.displayId != displayId || current.activePackage == packageName) return@post
            val next = current.copy(activePackage = packageName)
            snapshot = next
            presentation?.submit(next.items, packageName)
        }
    }

    /** 请求立即回读任务列表（图标切换后无需等 2s 轮询）。 */
    fun requestRefresh() {
        refreshRequests.trySend(Unit)
    }

    private fun reconcile(app: Context) {
        val want = desiredDisplayId
        if (want <= 0) {
            dismiss()
            return
        }
        val wantH = desiredHeightPx
        if (shownDisplayId == want && shownHeightPx == wantH && presentation?.isShowing == true) return
        dismiss()
        try {
            val display = app.getSystemService(DisplayManager::class.java)?.getDisplay(want)
                ?: error("display=$want unavailable")
            if (!display.isValid) error("display=$want invalid")
            val next = LockTaskbarPresentation(app, display, wantH)
            next.show()
            presentation = next
            shownDisplayId = want
            shownHeightPx = wantH
            lastError = null
            val cached = if (lastGoodDisplayId == want) lastGoodItems else emptyList()
            val cachedActive = if (lastGoodDisplayId == want) lastGoodActive else null
            snapshot = Snapshot(want, wantH, cached, cachedActive)
            if (cached.isNotEmpty()) next.submit(cached, cachedActive)
            DexCarRepo.log("CARUI: lock_taskbar show display=$want height=$wantH cachedItems=${cached.size}")
            startRefresh(app, next, want, wantH)
        } catch (t: Throwable) {
            presentation = null
            shownDisplayId = -1
            shownHeightPx = 0
            snapshot = Snapshot(-1, 0, emptyList(), null)
            val message = "${t.javaClass.simpleName}: ${t.message.orEmpty().take(120)}"
            val now = SystemClock.elapsedRealtime()
            if (message != lastError || now - lastFailureLogAt >= 10_000L) {
                lastError = message
                lastFailureLogAt = now
                DexCarRepo.log("CARUI: lock_taskbar show failed display=$want $message")
            }
            scheduleRetry(app, want)
        }
    }

    private fun scheduleRetry(app: Context, displayId: Int) {
        if (retryScheduled) return
        retryScheduled = true
        main.postDelayed({
            retryScheduled = false
            if (desiredDisplayId == displayId) reconcile(app.applicationContext)
        }, RETRY_DELAY_MS)
    }

    private fun dismiss() {
        refreshJob?.cancel()
        refreshJob = null
        val old = presentation
        presentation = null
        shownDisplayId = -1
        shownHeightPx = 0
        snapshot = Snapshot(-1, 0, emptyList(), null)
        if (old != null) {
            runCatching { if (old.isShowing) old.dismiss() }
            DexCarRepo.log("CARUI: lock_taskbar hide")
        }
    }

    private fun startRefresh(app: Context, p: LockTaskbarPresentation, displayId: Int, heightPx: Int) {
        refreshJob?.cancel()
        while (refreshRequests.tryReceive().isSuccess) Unit
        refreshJob = io.launch {
            var firstLoad = true
            var emptyAttempts = 0
            while (isActive) {
                val startedAt = SystemClock.uptimeMillis()
                val tasks = try {
                    DexWindowControl.recentTasks(displayId)
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    emptyList()
                }
                if (!isActive) break
                val items = tasks
                    .take(DexLockTaskbarLayout.MAX_VISIBLE_ICONS)
                    .map { task ->
                        val visual = TaskbarVisualCache.get(app, task.packageName)
                        DexLockTaskbarItem(
                            task = task,
                            label = visual.label,
                            icon = visual.icon,
                            avatarColor = TaskbarVisualCache.avatarColorOf(task.packageName),
                        )
                    }
                val active = items.firstOrNull()?.packageName
                val costMs = SystemClock.uptimeMillis() - startedAt
                var shownCount = items.size
                var shownActive = active
                var fallbackSnapshot = false
                var fallbackAvailable = false
                val refreshed = withContext(Dispatchers.Main.immediate) {
                    if (presentation !== p || shownDisplayId != displayId) return@withContext false
                    val cached = if (lastGoodDisplayId == displayId) lastGoodItems else emptyList()
                    val cachedActive = if (lastGoodDisplayId == displayId) lastGoodActive else null
                    if (items.isNotEmpty()) {
                        lastGoodDisplayId = displayId
                        lastGoodItems = items
                        lastGoodActive = active
                    }
                    val displayItems = if (items.isNotEmpty()) items else cached
                    val displayActive = if (items.isNotEmpty()) active else cachedActive
                    fallbackSnapshot = items.isEmpty() && cached.isNotEmpty()
                    fallbackAvailable = cached.isNotEmpty()
                    shownCount = displayItems.size
                    shownActive = displayActive
                    val next = Snapshot(displayId, heightPx, displayItems, displayActive)
                    snapshot = next
                    p.submit(displayItems, displayActive)
                    true
                }
                if (firstLoad && refreshed) {
                    emptyAttempts++
                    // 锁屏瞬间任务列表可能还没稳定（首读经常 items=0），若立刻转入 12 秒周期，
                    // 用户会看到一条只有三键、没有应用图标的“空任务栏”。空列表时 600ms 快速重试。
                    if (items.isNotEmpty() || emptyAttempts >= 4) {
                        firstLoad = false
                        DexCarRepo.log(
                            "CARUI: lock_taskbar loaded display=$displayId items=$shownCount " +
                                "active=${shownActive ?: "none"} rawItems=${items.size} " +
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

    private data class Visual(val label: String, val icon: Bitmap?)

    /** 应用图标/名称缓存：锁屏常驻期间每 2s 轮询不应重复解码图标。 */
    private object TaskbarVisualCache {
        private const val CACHE_ICON_MASK_PX = 96
        private val cache = ConcurrentHashMap<String, Visual>()
        private val palette = intArrayOf(
            0xFF3B82F6.toInt(), 0xFF8B5CF6.toInt(), 0xFFEC4899.toInt(), 0xFF14B8A6.toInt(),
            0xFFF59E0B.toInt(), 0xFFEF4444.toInt(), 0xFF22C55E.toInt(), 0xFF6366F1.toInt(),
        )

        fun get(context: Context, packageName: String): Visual {
            cache[packageName]?.let { return it }
            val loaded = runCatching {
                val appContext = context.applicationContext ?: context
                val pm = appContext.packageManager
                @Suppress("DEPRECATION")
                val info = pm.getApplicationInfo(packageName, 0)
                val label = runCatching { info.loadLabel(pm)?.toString() }
                    .getOrNull()
                    ?.takeIf { it.isNotBlank() }
                    ?: packageName.substringAfterLast('.')
                val drawable = runCatching { info.loadIcon(pm) }.getOrNull()
                    ?: runCatching { pm.getApplicationIcon(packageName) }.getOrNull()
                Visual(label = label, icon = drawable?.let { toBitmap(it, CACHE_ICON_MASK_PX) })
            }.getOrElse {
                Visual(label = packageName.substringAfterLast('.'), icon = null)
            }
            cache[packageName] = loaded
            return loaded
        }

        fun avatarColorOf(packageName: String): Int {
            val index = (packageName.hashCode() and 0x7fffffff) % palette.size
            return palette[index]
        }

        private fun toBitmap(drawable: Drawable, size: Int): Bitmap? = runCatching {
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            drawable.setBounds(0, 0, size, size)
            drawable.draw(canvas)
            bitmap
        }.getOrNull()
    }

    private class LockTaskbarPresentation(
        app: Context,
        display: Display,
        private val barHeightPx: Int,
    ) : Presentation(app, display) {
        private var barView: LockTaskbarView? = null
        private var pendingItems: List<DexLockTaskbarItem>? = null
        private var pendingActive: String? = null

        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            val w = window ?: return
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            )
            w.setGravity(Gravity.BOTTOM or Gravity.START)
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, barHeightPx)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                w.attributes = w.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
            val view = LockTaskbarView(context, barHeightPx)
            barView = view
            setContentView(view)
            pendingItems?.let { view.submit(it, pendingActive) }
        }

        fun submit(items: List<DexLockTaskbarItem>, activePackage: String?) {
            pendingItems = items
            pendingActive = activePackage
            barView?.submit(items, activePackage)
        }

        fun flashTap(x: Int) {
            barView?.flash(x)
        }
    }

    private class LockTaskbarView(
        context: Context,
        private val barHeight: Int,
    ) : View(context) {
        private val metrics = DexLockTaskbarLayout.metrics(barHeight)
        private val unit = barHeight.coerceIn(44, 100) / 56f
        private val strokeWidth = max(1.8f, 2.3f * unit)

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = 0x26FFFFFF
        }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val navPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = this@LockTaskbarView.strokeWidth
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = 0xF2FFFFFF.toInt()
        }
        private val pressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val badgePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val fallbackTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.WHITE
            textAlign = Paint.Align.CENTER
            textSize = metrics.iconSize * 0.46f
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        private val navPath = Path()
        private val clipPath = Path()
        private val iconRect = RectF()
        private val tempRect = RectF()
        private var gradientHeight = -1

        private var items: List<DexLockTaskbarItem> = emptyList()
        private var activePackage: String? = null
        private var pressedX = -1
        private var pressedUntil = 0L

        fun submit(newItems: List<DexLockTaskbarItem>, newActive: String?) {
            if (items == newItems && activePackage == newActive) return
            items = newItems
            activePackage = newActive
            invalidate()
        }

        fun flash(x: Int) {
            pressedX = x
            pressedUntil = SystemClock.uptimeMillis() + 160L
            invalidate()
            postDelayed({ invalidate() }, 170L)
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            ensureBackground(h)
            canvas.drawRect(0f, 0f, w, h, bgPaint)
            canvas.drawRect(0f, 0f, w, max(1f, 1.1f * unit), dividerPaint)

            val pressed = pressedX >= 0 && SystemClock.uptimeMillis() < pressedUntil
            if (pressed) {
                val nav = dexTaskbarNavAt(pressedX)
                if (nav != null) {
                    val cx = when (nav) {
                        DexTaskbarNav.RECENTS -> 53f
                        DexTaskbarNav.HOME -> 103f
                        DexTaskbarNav.BACK -> 153f
                    }
                    val half = 22f * unit
                    drawPill(canvas, cx - half, h / 2f - half, cx + half, h / 2f + half, 12f * unit, 0x38FFFFFF)
                } else {
                    val index = DexLockTaskbarLayout.itemIndexAt(pressedX, width, barHeight, items.size)
                    if (index != null) {
                        val m = metrics
                        val left = DexLockTaskbarLayout.itemLeft(index, barHeight).toFloat() + 2f * unit
                        val right = left + m.cellWidth - 4f * unit
                        val half = 22f * unit
                        drawPill(canvas, left, h / 2f - half, right, h / 2f + half, 12f * unit, 0x38FFFFFF)
                    }
                }
            }

            drawNavIcons(canvas, h)
            drawAppIcons(canvas, h)
            if (pressed) postInvalidateOnAnimation()
        }

        private fun ensureBackground(h: Float) {
            val key = h.toInt()
            if (gradientHeight == key) return
            gradientHeight = key
            bgPaint.shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0xF2181C24.toInt(), 0xF20D1015.toInt()),
                null,
                Shader.TileMode.CLAMP,
            )
        }

        private fun drawPill(
            canvas: Canvas,
            left: Float,
            top: Float,
            right: Float,
            bottom: Float,
            radius: Float,
            color: Int,
        ) {
            pressPaint.color = color
            canvas.drawRoundRect(left, top, right, bottom, radius, radius, pressPaint)
        }

        private fun drawNavIcons(canvas: Canvas, h: Float) {
            val cy = h / 2f
            // 三键中心与原生 DeX 任务栏一致（53 / 103 / 153）。
            drawRecents(canvas, 53f, cy)
            drawHome(canvas, 103f, cy)
            drawBack(canvas, 153f, cy)
        }

        private fun drawRecents(canvas: Canvas, cx: Float, cy: Float) {
            // 用圆角填充模拟原生“三竖条”多任务图标，比描边更清晰。
            val halfHeight = 7.5f * unit
            val gap = 4.2f * unit
            val halfWidth = 1.8f * unit
            val top = cy - halfHeight
            val bottom = cy + halfHeight
            pressPaint.color = navPaint.color
            for (i in -1..1) {
                val x = cx + i * gap
                tempRect.set(x - halfWidth, top, x + halfWidth, bottom)
                canvas.drawRoundRect(tempRect, halfWidth, halfWidth, pressPaint)
            }
        }

        private fun drawHome(canvas: Canvas, cx: Float, cy: Float) {
            navPath.reset()
            val roof = 8.5f * unit
            val wall = 7f * unit
            val bodyTop = cy - 0.5f * unit
            val bodyBottom = cy + 8.5f * unit
            navPath.moveTo(cx - roof, cy + 1f * unit)
            navPath.lineTo(cx, cy - 8f * unit)
            navPath.lineTo(cx + roof, cy + 1f * unit)
            navPath.moveTo(cx - wall, bodyTop)
            navPath.lineTo(cx - wall, bodyBottom)
            navPath.lineTo(cx + wall, bodyBottom)
            navPath.lineTo(cx + wall, bodyTop)
            canvas.drawPath(navPath, navPaint)
        }

        private fun drawBack(canvas: Canvas, cx: Float, cy: Float) {
            navPath.reset()
            val half = 7.5f * unit
            val tip = 3.5f * unit
            navPath.moveTo(cx + tip, cy - half)
            navPath.lineTo(cx - tip, cy)
            navPath.lineTo(cx + tip, cy + half)
            canvas.drawPath(navPath, navPaint)
        }

        private fun drawAppIcons(canvas: Canvas, h: Float) {
            val capacity = min(items.size, DexLockTaskbarLayout.capacity(width, barHeight))
            if (capacity <= 0) return
            val iconSize = metrics.iconSize.toFloat()
            val top = (h - iconSize) / 2f
            val radius = iconSize * 0.24f
            for (i in 0 until capacity) {
                val item = items[i]
                val left = DexLockTaskbarLayout.itemLeft(i, barHeight).toFloat()
                val cellCentre = left + metrics.cellWidth / 2f
                if (item.packageName == activePackage) {
                    val half = 22f * unit
                    drawPill(canvas, cellCentre - half, h / 2f - half, cellCentre + half, h / 2f + half, 12f * unit, 0x24FFFFFF)
                }
                val iconLeft = left + metrics.inset
                val iconTop = top
                iconRect.set(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
                val icon = item.icon
                if (icon != null && !icon.isRecycled) {
                    clipPath.reset()
                    clipPath.addRoundRect(iconRect, radius, radius, Path.Direction.CW)
                    canvas.save()
                    canvas.clipPath(clipPath)
                    canvas.drawBitmap(icon, null, iconRect, iconPaint)
                    canvas.restore()
                } else {
                    badgePaint.color = item.avatarColor
                    canvas.drawRoundRect(iconRect, radius, radius, badgePaint)
                    val text = (item.label.trim().firstOrNull()?.toString() ?: "?").uppercase()
                    val baseline = iconRect.centerY() - (fallbackTextPaint.ascent() + fallbackTextPaint.descent()) / 2f
                    canvas.drawText(text, iconRect.centerX(), baseline, fallbackTextPaint)
                }
            }
        }
    }
}