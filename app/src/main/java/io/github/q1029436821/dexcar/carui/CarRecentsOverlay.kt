package io.github.q1029436821.dexcar.carui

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
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import io.github.q1029436821.dexcar.session.DexCarRepo
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 车机自建多任务面板。
 *
 * 三星 DeX 副屏的原生 RecentsActivity 在 720p 虚拟屏上只画顶栏、任务卡片区域为空，
 * 无法用于切换/关闭应用。这里沿用锁屏应用抽屉的 GL 位图叠加层机制（不建 Window，
 * 不依赖 Presentation）：把最近任务画成不透明深色面板贴到任务栏上方，触摸由宿主
 * [CarUiCaster] 转入 [onFrame]。点击卡片调用 [DexWindowControl.bringTaskToFront]，
 * 卡片上的关闭按钮调用 [DexWindowControl.removeTask]。
 */
internal object CarRecentsOverlay {
    private const val PER_PAGE = 3
    private const val SWIPE_THRESHOLD_DP = 56f
    private const val SWIPE_SLOPE = 1.4f

    private data class Metrics(val width: Int, val height: Int, val scale: Float)

    private data class PageLayout(
        val pageCount: Int,
        val indices: List<Int>,
        val cards: List<RectF>,
        val closeChips: List<RectF>,
        val closePanel: RectF,
        val prev: RectF,
        val next: RectF,
        val indicatorY: Float,
    )

    private sealed class Hit {
        object ClosePanel : Hit()
        object Prev : Hit()
        object Next : Hit()
        data class Task(val taskIndex: Int) : Hit()
        data class CloseTask(val taskIndex: Int) : Hit()
        object None : Hit()
    }

    private val main = Handler(Looper.getMainLooper())
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var openDisplayId = -1
    private var openContext: Context? = null
    private var metrics: Metrics? = null
    private var tasks: List<DexWindowControl.DeckTask> = emptyList()
    private var visuals: List<DexLockTaskbarVisual?> = emptyList()
    private var currentPage = 0
    private var loading = false
    private var loadGeneration = 0
    private var loadJob: Job? = null
    /** 刚被“关闭”chip 移除的 taskId：`am stack remove` 返回成功后 ActivityTaskManager
     *  的 dump 仍可能短暂残留旧任务，重新读取时过滤掉，避免卡片已划掉又复活。 */
    private val recentlyRemoved = java.util.concurrent.ConcurrentHashMap<Int, Long>()

    private var tracking = false
    private var downX = 0
    private var downY = 0
    /** 面板关闭后的短暂触摸门禁：吞掉关闭按钮/卡片的余波，避免透传到桌面误开应用。 */
    @Volatile private var touchGuardUntil = 0L

    fun isOpenFor(displayId: Int): Boolean = displayId > 0 && openDisplayId == displayId

    fun shouldSwallowTouch(): Boolean = SystemClock.uptimeMillis() < touchGuardUntil

    /** 任务栏 Recents 按钮：开则关、关则开。 */
    fun toggle(app: Context, displayId: Int, screenW: Int, screenH: Int, barHeightPx: Int) {
        val ctx = app.applicationContext ?: app
        main.post {
            if (openDisplayId == displayId) {
                closeOnMain(displayId, "recents_button")
            } else {
                openOnMain(ctx, displayId, screenW, screenH, barHeightPx)
            }
        }
    }

    fun open(app: Context, displayId: Int, screenW: Int, screenH: Int, barHeightPx: Int) {
        val ctx = app.applicationContext ?: app
        main.post {
            if (openDisplayId == displayId) return@post
            openOnMain(ctx, displayId, screenW, screenH, barHeightPx)
        }
    }

    fun closeForDisplay(displayId: Int, reason: String) {
        if (displayId <= 0 || openDisplayId != displayId) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            closeOnMain(displayId, reason)
        } else {
            main.post { if (openDisplayId == displayId) closeOnMain(displayId, reason) }
        }
    }

    fun closeAll(reason: String) {
        val target = openDisplayId
        if (target <= 0) return
        main.post { if (openDisplayId == target) closeOnMain(target, reason) }
    }

    suspend fun closeAndAwait(displayId: Int, timeoutMs: Long = 700L): Boolean {
        if (!isOpenFor(displayId)) return true
        closeForDisplay(displayId, "await")
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            delay(15)
            if (!isOpenFor(displayId)) return true
        }
        return !isOpenFor(displayId)
    }

    fun cancelGesture() {
        tracking = false
    }

    /** 主线程调用：处理面板内容区的触摸（底栏仍走原有任务栏点击逻辑）。 */
    fun onFrame(frame: CarTouchFrame) {
        if (openDisplayId <= 0) return
        when (frame.masked) {
            MotionEvent.ACTION_DOWN -> {
                tracking = frame.pointerCount == 1
                downX = frame.x
                downY = frame.y
            }
            MotionEvent.ACTION_MOVE -> Unit
            MotionEvent.ACTION_UP -> {
                if (!tracking) return
                tracking = false
                val m = metrics ?: return
                val threshold = SWIPE_THRESHOLD_DP * m.scale
                val dx = frame.x - downX
                val dy = frame.y - downY
                if (abs(dx) >= threshold && abs(dx) > abs(dy) * SWIPE_SLOPE) {
                    turnPage(if (dx < 0) 1 else -1)
                } else {
                    handleTap(frame.x, frame.y)
                }
            }
            MotionEvent.ACTION_CANCEL -> tracking = false
            else -> if (frame.masked == MotionEvent.ACTION_POINTER_DOWN) tracking = false
        }
    }

    private fun openOnMain(ctx: Context, displayId: Int, screenW: Int, screenH: Int, barHeightPx: Int) {
        val comp = DexWallpaperCompositor.active
        if (comp == null || displayId <= 0 || screenW <= 0 || screenH <= barHeightPx || barHeightPx <= 0) {
            DexCarRepo.log(
                "DEX: car_recents open skipped display=$displayId compositor=${comp != null} " +
                    "screen=${screenW}x$screenH bar=$barHeightPx",
            )
            return
        }
        DexLockAppDrawer.closeForDisplay(displayId, "recents_open")
        val contentH = screenH - barHeightPx
        metrics = Metrics(screenW, contentH, (screenW / 1280f).coerceIn(0.75f, 1.8f))
        openContext = ctx
        openDisplayId = displayId
        tasks = emptyList()
        visuals = emptyList()
        currentPage = 0
        loading = true
        tracking = false
        touchGuardUntil = 0L
        DexDisplayState.setOverlays(false, false)
        DexDisplayState.markRecentsClosed()
        renderAndUpload()
        DexCarRepo.log("DEX: car_recents open display=$displayId content=${screenW}x$contentH")
        reload(displayId)
    }

    private fun closeOnMain(displayId: Int, reason: String) {
        val closing = openDisplayId
        if (closing <= 0 && metrics == null) return
        openDisplayId = -1
        openContext = null
        metrics = null
        tasks = emptyList()
        visuals = emptyList()
        currentPage = 0
        loading = false
        tracking = false
        touchGuardUntil = SystemClock.uptimeMillis() + 320L
        loadGeneration++
        loadJob?.cancel()
        loadJob = null
        runCatching { DexWallpaperCompositor.active?.setOverlayBitmap(null, 0) }
        DexLockTaskbar.requestRefresh()
        DexCarRepo.log(
            "DEX: car_recents close display=${if (displayId > 0) displayId else closing} " +
                "reason=$reason touchGuardMs=320",
        )
    }

    private fun reload(displayId: Int) {
        val ctx = openContext ?: return
        val generation = ++loadGeneration
        loadJob?.cancel()
        loadJob = io.launch {
            val list = try {
                DexWindowControl.recentTasks(displayId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                DexCarRepo.log("DEX: car_recents load failed ${t.javaClass.simpleName}: ${t.message}")
                emptyList()
            }
            val loadedAt = SystemClock.uptimeMillis()
            runCatching { recentlyRemoved.entries.removeIf { loadedAt - it.value > 6_000L } }
            val live = list.filterNot { task ->
                val removedAt = recentlyRemoved[task.taskId]
                removedAt != null && loadedAt - removedAt < 6_000L
            }
            val loadedVisuals = live.map { task ->
                runCatching { DexLockTaskbarVisuals.get(ctx, task.packageName) }.getOrNull()
            }
            main.post {
                if (openDisplayId != displayId || generation != loadGeneration) return@post
                tasks = live
                visuals = loadedVisuals
                loading = false
                val pageCount = pageCountFor(live.size)
                currentPage = currentPage.coerceIn(0, (pageCount - 1).coerceAtLeast(0))
                renderAndUpload()
                DexCarRepo.log(
                    "DEX: car_recents loaded display=$displayId count=${live.size} " +
                        "tasks=${live.joinToString(",") { "${it.taskId}:${it.packageName}" }.take(180)}",
                )
            }
        }
    }

    private fun pageCountFor(count: Int): Int = max(1, ceil(count / PER_PAGE.toDouble()).toInt())

    private fun turnPage(delta: Int) {
        val pageCount = pageCountFor(tasks.size)
        val next = (currentPage + delta).coerceIn(0, pageCount - 1)
        if (next == currentPage) return
        currentPage = next
        renderAndUpload()
    }

    private fun handleTap(x: Int, y: Int) {
        val m = metrics ?: return
        when (val hit = hitTest(m, x.toFloat(), y.toFloat())) {
            Hit.ClosePanel -> closeOnMain(openDisplayId, "close_button")
            Hit.Prev -> turnPage(-1)
            Hit.Next -> turnPage(1)
            is Hit.Task -> switchToTask(hit.taskIndex)
            is Hit.CloseTask -> dismissTask(hit.taskIndex)
            Hit.None -> Unit
        }
    }

    private fun switchToTask(index: Int) {
        val displayId = openDisplayId
        if (displayId <= 0) return
        val task = tasks.getOrNull(index) ?: return
        closeOnMain(displayId, "switch ${task.packageName}")
        DexDisplayState.setDesktopVisible(false)
        DexDisplayState.setOverlays(false, false)
        DexDisplayState.markRecentsClosed()
        DexCarRepo.log(
            "DEX: car_recents switch display=$displayId taskId=${task.taskId} pkg=${task.packageName}",
        )
        io.launch {
            val result = try {
                DexWindowControl.bringTaskToFront(task, displayId)
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                "ERR ${t.javaClass.simpleName}: ${t.message}"
            }
            DexCarRepo.log(
                "DEX: car_recents switch result taskId=${task.taskId} pkg=${task.packageName} $result",
            )
            delay(220)
            DexLockTaskbar.requestRefresh()
        }
    }

    private fun dismissTask(index: Int) {
        val displayId = openDisplayId
        if (displayId <= 0) return
        val task = tasks.getOrNull(index) ?: return
        DexCarRepo.log("DEX: car_recents remove display=$displayId taskId=${task.taskId} pkg=${task.packageName}")
        io.launch {
            val removed = runCatching { DexWindowControl.removeTask(task.taskId) }.getOrDefault(false)
            if (removed) recentlyRemoved[task.taskId] = SystemClock.uptimeMillis()
            DexCarRepo.log("DEX: car_recents remove result taskId=${task.taskId} ok=$removed")
            delay(180)
            main.post {
                if (openDisplayId == displayId) {
                    // 本地先移除，面板立即反馈；随后再读一次真实任务栈对齐。
                    tasks = tasks.filterNot { it.taskId == task.taskId }
                    if (visuals.size == tasks.size + 1) {
                        visuals = tasks.map { t ->
                            runCatching { DexLockTaskbarVisuals.peek(t.packageName) }.getOrNull()
                        }
                    }
                    currentPage = currentPage.coerceIn(0, (pageCountFor(tasks.size) - 1).coerceAtLeast(0))
                    renderAndUpload()
                    reload(displayId)
                }
            }
        }
    }

    private fun layoutFor(m: Metrics, count: Int): PageLayout {
        val s = m.scale
        val pad = 36f * s
        val top = 122f * s
        val bottom = m.height - 52f * s
        val gap = 26f * s
        val cardW = ((m.width - pad * 2 - gap * 2) / 3f).coerceAtLeast(120f)
        val cardH = (bottom - top).coerceAtLeast(220f)
        val pageCount = pageCountFor(count)
        val start = currentPage * PER_PAGE
        val indices = (start until min(start + PER_PAGE, count)).toList()
        val cards = ArrayList<RectF>()
        val chips = ArrayList<RectF>()
        for (col in indices.indices) {
            val left = pad + col * (cardW + gap)
            val card = RectF(left, top, left + cardW, top + cardH)
            cards += card
            val chipW = min(cardW - 48f * s, 190f * s)
            val chipH = 50f * s
            val cx = card.centerX()
            val chipBottom = card.bottom - 24f * s
            chips += RectF(cx - chipW / 2f, chipBottom - chipH, cx + chipW / 2f, chipBottom)
        }
        val r = 26f * s
        val closeCx = m.width - pad - r
        val closeCy = 54f * s
        val closePanel = RectF(closeCx - r, closeCy - r, closeCx + r, closeCy + r)
        val arrowCy = m.height / 2f
        val arrowR = 28f * s
        val prev = RectF(16f * s, arrowCy - arrowR, 16f * s + arrowR * 2, arrowCy + arrowR)
        val next = RectF(m.width - 16f * s - arrowR * 2, arrowCy - arrowR, m.width - 16f * s, arrowCy + arrowR)
        return PageLayout(pageCount, indices, cards, chips, closePanel, prev, next, m.height - 22f * s)
    }

    private fun hitTest(m: Metrics, x: Float, y: Float): Hit {
        val layout = layoutFor(m, tasks.size)
        if (layout.closePanel.contains(x, y)) return Hit.ClosePanel
        if (layout.pageCount > 1) {
            if (layout.prev.contains(x, y)) return Hit.Prev
            if (layout.next.contains(x, y)) return Hit.Next
        }
        for (i in layout.indices.indices) {
            val close = layout.closeChips.getOrNull(i)
            if (close != null && close.contains(x, y)) return Hit.CloseTask(layout.indices[i])
            if (layout.cards[i].contains(x, y)) return Hit.Task(layout.indices[i])
        }
        return Hit.None
    }

    private fun renderAndUpload() {
        val m = metrics ?: return
        val ctx = openContext ?: return
        if (openDisplayId <= 0) return
        val comp = DexWallpaperCompositor.active
        if (comp == null) {
            DexCarRepo.log("DEX: car_recents render skipped compositor=null")
            return
        }
        val bitmap = runCatching {
            render(m, tasks, visuals, currentPage, loading)
        }.getOrElse {
            DexCarRepo.log("DEX: car_recents render failed ${it.javaClass.simpleName}: ${it.message}")
            null
        } ?: return
        comp.setOverlayBitmap(bitmap, m.height)
    }

    private fun render(
        m: Metrics,
        list: List<DexWindowControl.DeckTask>,
        taskVisuals: List<DexLockTaskbarVisual?>,
        page: Int,
        loading: Boolean,
    ): Bitmap {
        val s = m.scale
        val bitmap = Bitmap.createBitmap(m.width, m.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, m.height.toFloat(),
                Color.rgb(17, 24, 39), Color.rgb(9, 14, 26),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, m.width.toFloat(), m.height.toFloat(), bg)
        val layout = layoutFor(m, list.size)

        val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 34f * s
            typeface = Typeface.DEFAULT_BOLD
            textAlign = Paint.Align.LEFT
        }
        val subPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(170, 255, 255, 255)
            textSize = 22f * s
            typeface = Typeface.DEFAULT
        }
        canvas.drawText("最近任务", 40f * s, 66f * s, titlePaint)
        if (!loading) {
            canvas.drawText("共 ${list.size} 个应用", 170f * s, 66f * s, subPaint)
        }

        // 关闭整个面板的右上角圆钮 + 叉号。
        val closeBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(40, 255, 255, 255) }
        canvas.drawCircle(layout.closePanel.centerX(), layout.closePanel.centerY(), layout.closePanel.width() / 2f, closeBg)
        val xPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            strokeWidth = 4f * s
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
        }
        val cx = layout.closePanel.centerX()
        val cy = layout.closePanel.centerY()
        val xr = 10f * s
        canvas.drawLine(cx - xr, cy - xr, cx + xr, cy + xr, xPaint)
        canvas.drawLine(cx - xr, cy + xr, cx + xr, cy - xr, xPaint)

        if (loading && list.isEmpty()) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(200, 255, 255, 255)
                textSize = 30f * s
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText("正在读取最近任务…", m.width / 2f, m.height / 2f, p)
            return bitmap
        }
        if (list.isEmpty()) {
            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(190, 255, 255, 255)
                textSize = 30f * s
                textAlign = Paint.Align.CENTER
            }
            canvas.drawText("暂无最近任务", m.width / 2f, m.height / 2f, p)
            return bitmap
        }

        val cardFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(30, 41, 59) }
        val cardStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(46, 255, 255, 255)
            style = Paint.Style.STROKE
            strokeWidth = 2f * s
        }
        val chipFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(34, 255, 255, 255) }
        val chipText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 255, 255, 255)
            textSize = 22f * s
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        val namePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 29f * s
            textAlign = Paint.Align.CENTER
            typeface = Typeface.DEFAULT_BOLD
        }
        val radius = 26f * s
        for (i in layout.indices.indices) {
            val itemIndex = layout.indices[i]
            val card = layout.cards[i]
            val task = list[itemIndex]
            val visual = taskVisuals.getOrNull(itemIndex)
            canvas.drawRoundRect(card, radius, radius, cardFill)
            canvas.drawRoundRect(card, radius, radius, cardStroke)

            val iconSize = (112f * s).roundToInt()
            val iconCx = card.centerX()
            val iconCy = card.top + card.height() * 0.36f
            val icon = visual?.icon
            if (icon != null && !icon.isRecycled) {
                val dst = RectF(iconCx - iconSize / 2f, iconCy - iconSize / 2f, iconCx + iconSize / 2f, iconCy + iconSize / 2f)
                canvas.drawBitmap(icon, null, dst, Paint(Paint.FILTER_BITMAP_FLAG))
            } else {
                val label = visual?.label ?: task.packageName.substringAfterLast('.').take(2)
                val avatar = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = DexLockTaskbarVisuals.avatarColorOf(task.packageName)
                }
                canvas.drawCircle(iconCx, iconCy, iconSize * 0.42f, avatar)
                val ch = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = Color.WHITE
                    textSize = 38f * s
                    textAlign = Paint.Align.CENTER
                    typeface = Typeface.DEFAULT_BOLD
                }
                canvas.drawText(label.take(1), iconCx, iconCy + 13f * s, ch)
            }

            val label = visual?.label?.takeIf { it.isNotBlank() }
                ?: task.packageName.substringAfterLast('.')
            val maxChars = 10
            val shown = if (label.length > maxChars) label.take(maxChars - 1) + "…" else label
            canvas.drawText(shown, iconCx, card.top + card.height() * 0.64f, namePaint)
            canvas.drawText("点击切换", iconCx, card.top + card.height() * 0.72f, subPaint.apply { textAlign = Paint.Align.CENTER })

            val chip = layout.closeChips[i]
            canvas.drawRoundRect(chip, chip.height() / 2f, chip.height() / 2f, chipFill)
            canvas.drawText("关闭", chip.centerX(), chip.centerY() + 8f * s, chipText)
        }

        if (layout.pageCount > 1) {
            val arrowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(235, 255, 255, 255)
                strokeWidth = 4f * s
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
            }
            drawChevron(canvas, layout.prev.centerX(), layout.prev.centerY(), 10f * s, true, arrowPaint)
            drawChevron(canvas, layout.next.centerX(), layout.next.centerY(), 10f * s, false, arrowPaint)
            val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(110, 255, 255, 255) }
            val activeDot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
            val spacing = 22f * s
            val startX = m.width / 2f - (layout.pageCount - 1) * spacing / 2f
            for (p in 0 until layout.pageCount) {
                val paint = if (p == page) activeDot else dotPaint
                canvas.drawCircle(startX + p * spacing, layout.indicatorY, 5f * s, paint)
            }
        }
        return bitmap
    }

    private fun drawChevron(canvas: Canvas, cx: Float, cy: Float, r: Float, left: Boolean, paint: Paint) {
        val path = Path()
        if (left) {
            path.moveTo(cx + r * 0.5f, cy - r)
            path.lineTo(cx - r * 0.5f, cy)
            path.lineTo(cx + r * 0.5f, cy + r)
        } else {
            path.moveTo(cx - r * 0.5f, cy - r)
            path.lineTo(cx + r * 0.5f, cy)
            path.lineTo(cx - r * 0.5f, cy + r)
        }
        canvas.drawPath(path, paint)
    }
}
