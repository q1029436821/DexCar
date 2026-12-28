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
import android.graphics.drawable.Drawable
import android.os.SystemClock
import android.view.View
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.max
import kotlin.math.min

/** 补位任务栏里的一个图标条目（与 Presentation/进程解耦，shell 进程也能画）。 */
internal data class DexLockTaskbarBarEntry(
    val packageName: String,
    val label: String,
    val icon: Bitmap?,
    val avatarColor: Int,
)

internal data class DexLockTaskbarVisual(val label: String, val icon: Bitmap?)

/**
 * 应用图标/名称缓存：锁屏常驻期间不应重复解码图标。
 * 宿主进程与 shell 进程（补位任务栏窗口）共用同一套加载逻辑。
 */
internal object DexLockTaskbarVisuals {
    private const val CACHE_ICON_MASK_PX = 96
    private val cache = ConcurrentHashMap<String, DexLockTaskbarVisual>()
    private val palette = intArrayOf(
        0xFF3B82F6.toInt(), 0xFF8B5CF6.toInt(), 0xFFEC4899.toInt(), 0xFF14B8A6.toInt(),
        0xFFF59E0B.toInt(), 0xFFEF4444.toInt(), 0xFF22C55E.toInt(), 0xFF6366F1.toInt(),
    )

    fun peek(packageName: String): DexLockTaskbarVisual? = cache[packageName]

    fun get(context: Context, packageName: String, fallbackLabel: String? = null): DexLockTaskbarVisual {
        cache[packageName]?.let { cached ->
            if (fallbackLabel.isNullOrBlank() || cached.label == fallbackLabel) return cached
            return cached.copy(label = fallbackLabel)
        }
        val loaded = runCatching {
            val appContext = context.applicationContext ?: context
            val pm = appContext.packageManager
            @Suppress("DEPRECATION")
            val info = pm.getApplicationInfo(packageName, 0)
            val label = runCatching { info.loadLabel(pm)?.toString() }
                .getOrNull()
                ?.takeIf { it.isNotBlank() }
                ?: fallbackLabel?.takeIf { it.isNotBlank() }
                ?: packageName.substringAfterLast('.')
            val drawable = runCatching { info.loadIcon(pm) }.getOrNull()
                ?: runCatching { pm.getApplicationIcon(packageName) }.getOrNull()
            DexLockTaskbarVisual(label = label, icon = drawable?.let { toBitmap(it, CACHE_ICON_MASK_PX) })
        }.getOrElse {
            DexLockTaskbarVisual(
                label = fallbackLabel?.takeIf { it.isNotBlank() } ?: packageName.substringAfterLast('.'),
                icon = null,
            )
        }
        cache[packageName] = loaded
        return loaded
    }

    fun avatarColorOf(packageName: String): Int {
        val index = (packageName.hashCode() and 0x7fffffff) % palette.size
        return palette[index]
    }

    fun entryOf(context: Context, packageName: String, fallbackLabel: String? = null): DexLockTaskbarBarEntry {
        val visual = get(context, packageName, fallbackLabel)
        return DexLockTaskbarBarEntry(
            packageName = packageName,
            label = fallbackLabel?.takeIf { it.isNotBlank() } ?: visual.label,
            icon = visual.icon,
            avatarColor = avatarColorOf(packageName),
        )
    }

    private fun toBitmap(drawable: Drawable, size: Int): Bitmap? = runCatching {
        val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        drawable.setBounds(0, 0, size, size)
        drawable.draw(canvas)
        bitmap
    }.getOrNull()
}

/**
 * 补位任务栏自绘 View：三键导航 + 运行中应用图标。
 * 只负责画和按压反馈，窗口不接收触摸（NOT_TOUCHABLE），点击由宿主 `taskbarTap` 分发。
 */
internal class DexLockTaskbarBarView(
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
        strokeWidth = this@DexLockTaskbarBarView.strokeWidth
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

    private var items: List<DexLockTaskbarBarEntry> = emptyList()
    private var activePackage: String? = null
    private var pressedX = -1
    private var pressedUntil = 0L

    fun submit(newItems: List<DexLockTaskbarBarEntry>, newActive: String?) {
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
        val pressedNow = pressedX >= 0 && SystemClock.uptimeMillis() < pressedUntil
        drawBar(canvas, width.toFloat(), height.toFloat(), if (pressedNow) pressedX else -1)
        if (pressedNow) postInvalidateOnAnimation()
    }

    /**
     * 把当前任务栏状态画进离屏 Canvas（Bitmap），供壁纸合成器作为视频叠加层上传到 GL。
     * 用于锁屏补位任务栏：不创建任何 Window，因此不会在锁屏时被系统隐藏。
     */
    fun drawSnapshot(
        canvas: Canvas,
        width: Int,
        height: Int,
        entries: List<DexLockTaskbarBarEntry>,
        active: String?,
        pressedAt: Int = -1,
        drawerOpen: Boolean = false,
    ) {
        items = entries
        activePackage = active
        drawBar(canvas, width.toFloat(), height.toFloat(), pressedAt, drawerOpen)
    }

    private fun drawBar(canvas: Canvas, w: Float, h: Float, pressedAt: Int, drawerOpen: Boolean = false) {
        if (w <= 0f || h <= 0f) return
        ensureBackground(h)
        canvas.drawRect(0f, 0f, w, h, bgPaint)
        canvas.drawRect(0f, 0f, w, max(1f, 1.1f * unit), dividerPaint)

        if (pressedAt >= 0) {
            val nav = dexTaskbarNavAt(pressedAt)
            if (nav != null) {
                val cx = when (nav) {
                    DexTaskbarNav.RECENTS -> 53f
                    DexTaskbarNav.HOME -> 103f
                    DexTaskbarNav.BACK -> 153f
                }
                val half = 22f * unit
                drawPill(canvas, cx - half, h / 2f - half, cx + half, h / 2f + half, 12f * unit, 0x38FFFFFF)
            } else if (DexLockTaskbarLayout.isAppsButtonAt(pressedAt, w.toInt(), barHeight)) {
                val cx = DexLockTaskbarLayout.appsButtonCenterX(w.toInt(), barHeight).toFloat()
                val half = 22f * unit
                drawPill(canvas, cx - half, h / 2f - half, cx + half, h / 2f + half, 12f * unit, 0x48FFFFFF)
            } else {
                val index = DexLockTaskbarLayout.itemIndexAt(pressedAt, w.toInt(), barHeight, items.size)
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
        drawAppIcons(canvas, w, h)
        drawAppsButton(canvas, w, h, drawerOpen)
    }

    private fun ensureBackground(h: Float) {
        val key = h.toInt()
        if (gradientHeight == key) return
        gradientHeight = key
        // 合成器叠加层直接盖在视频画面底部，必须完全不透明：锁屏切换瞬间若原生任务栏
        // 还残留半帧，半透明会让两侧图标叠影，看起来像花屏。
        bgPaint.shader = LinearGradient(
            0f, 0f, 0f, h,
            intArrayOf(0xFF181C24.toInt(), 0xFF0D1015.toInt()),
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

    private fun drawAppsButton(canvas: Canvas, w: Float, h: Float, drawerOpen: Boolean) {
        val cx = DexLockTaskbarLayout.appsButtonCenterX(w.toInt(), barHeight)
        if (cx <= 0) return
        val cy = h / 2f
        if (drawerOpen) {
            val half = 22f * unit
            drawPill(canvas, cx - half, cy - half, cx + half, cy + half, 12f * unit, 0x2EFFFFFF)
        }
        // 3×3 网格：和系统 DeX 任务栏的“所有应用”入口语义一致，锁屏补位栏里也能一眼认出。
        val dot = 3.2f * unit
        val step = 7.4f * unit
        pressPaint.color = if (drawerOpen) 0xFFFFFFFF.toInt() else 0xE6FFFFFF.toInt()
        for (row in -1..1) {
            for (col in -1..1) {
                val x = cx + col * step
                val y = cy + row * step
                tempRect.set(x - dot, y - dot, x + dot, y + dot)
                canvas.drawRoundRect(tempRect, dot * 0.55f, dot * 0.55f, pressPaint)
            }
        }
    }

    private fun drawAppIcons(canvas: Canvas, w: Float, h: Float) {
        val capacity = min(items.size, DexLockTaskbarLayout.capacity(w.toInt(), barHeight))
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