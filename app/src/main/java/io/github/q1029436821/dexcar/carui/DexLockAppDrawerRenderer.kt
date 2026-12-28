package io.github.q1029436821.dexcar.carui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils

/**
 * 锁屏“所有应用”抽屉的自绘位图：深色背景 + 网格图标 + 页码/翻页 + 关闭按钮。
 * 不含任何 Android View/Window，锁屏时也能随视频流稳定显示。
 */
internal object DexLockAppDrawerRenderer {
    fun render(
        m: DexLockAppDrawerLayout.Metrics,
        apps: List<DexDrawerApp>,
        page: Int,
        loading: Boolean,
        iconFor: (String) -> Bitmap?,
    ): Bitmap {
        val bitmap = Bitmap.createBitmap(m.width, m.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val w = m.width.toFloat()
        val h = m.height.toFloat()

        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, h,
                intArrayOf(0xFF0B0F15.toInt(), 0xFF151B25.toInt()),
                null,
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, w, h, bg)

        val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = maxOf(2f, m.iconSize * 0.045f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        val title = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF5F7FA.toInt()
            textSize = (m.headerHeight * 0.39f).coerceIn(20f, 30f)
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val subtitle = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0x99FFFFFF.toInt()
            textSize = (m.headerHeight * 0.27f).coerceIn(13f, 18f)
        }
        val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xF0FFFFFF.toInt()
            textSize = m.labelTextSize
            textAlign = Paint.Align.CENTER
        }
        val avatarText = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = m.iconSize * 0.46f
            textAlign = Paint.Align.CENTER
            typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        }
        val message = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xCCFFFFFF.toInt()
            textSize = (m.width * 0.022f).coerceIn(18f, 30f)
            textAlign = Paint.Align.CENTER
        }

        // 顶部标题栏（与网格之间一条细分隔线）。
        val headerCy = m.headerHeight / 2f
        val titleBase = headerCy - (title.ascent() + title.descent()) / 2f
        canvas.drawText("所有应用", m.marginX.toFloat(), titleBase, title)
        val titleWidth = title.measureText("所有应用")
        val countText = if (loading) "读取中…" else "共 ${apps.size} 个"
        val subBase = headerCy - (subtitle.ascent() + subtitle.descent()) / 2f
        canvas.drawText(countText, m.marginX + titleWidth + 18f, subBase, subtitle)
        fill.color = 0x1FFFFFFF
        canvas.drawRect(0f, m.headerHeight - 1f, w, m.headerHeight.toFloat(), fill)

        // 关闭按钮。
        val close = DexLockAppDrawerLayout.closeBox(m)
        fill.color = 0x22FFFFFF
        canvas.drawRoundRect(close.left, close.top, close.right, close.bottom, 12f, 12f, fill)
        line.color = 0xE6FFFFFF.toInt()
        val cx = close.left + (close.right - close.left) * 0.31f
        val cy = close.top + (close.bottom - close.top) * 0.31f
        val cRight = close.right - (close.right - close.left) * 0.31f
        val cBottom = close.bottom - (close.bottom - close.top) * 0.31f
        canvas.drawLine(cx, cy, cRight, cBottom, line)
        canvas.drawLine(cRight, cy, cx, cBottom, line)

        val pageCount = DexLockAppDrawerLayout.pageCount(apps.size, m.pageSize)
        val safePage = DexLockAppDrawerLayout.clampPage(page, pageCount)
        val startIndex = DexLockAppDrawerLayout.pageItemsStart(safePage, m.pageSize, apps.size)
        val itemCount = DexLockAppDrawerLayout.pageItemsCount(safePage, m.pageSize, apps.size)

        if (loading && apps.isEmpty()) {
            drawCentered(canvas, m, "正在加载应用…", message)
        } else if (!loading && apps.isEmpty()) {
            drawCentered(canvas, m, "没有可打开的应用", message)
        } else {
            val iconSize = m.iconSize
            val radius = iconSize * 0.24f
            val iconLeftPad = (m.cellWidth - iconSize) / 2f
            val labelHeight = m.labelTextSize * 1.25f
            val gap = 6f
            val contentH = iconSize + gap + labelHeight
            val iconRect = RectF()
            val clipPath = Path()
            for (i in 0 until itemCount) {
                val app = apps.getOrNull(startIndex + i) ?: continue
                val col = i % m.columns
                val row = i / m.columns
                val cellLeft = m.marginX + col * m.cellWidth
                val cellTop = m.gridTop + row * m.cellHeight
                val iconTop = cellTop + ((m.cellHeight - contentH) / 2f).coerceAtLeast(4f)
                val iconLeft = cellLeft + iconLeftPad
                iconRect.set(iconLeft, iconTop, iconLeft + iconSize, iconTop + iconSize)
                val icon = iconFor(app.packageName)
                if (icon != null && !icon.isRecycled) {
                    clipPath.reset()
                    clipPath.addRoundRect(iconRect, radius, radius, Path.Direction.CW)
                    canvas.save()
                    canvas.clipPath(clipPath)
                    canvas.drawBitmap(icon, null, iconRect, fill)
                    canvas.restore()
                } else {
                    fill.color = DexLockTaskbarVisuals.avatarColorOf(app.packageName)
                    canvas.drawRoundRect(iconRect, radius, radius, fill)
                    val initial = app.label.trim().firstOrNull()?.toString()?.uppercase() ?: "?"
                    val base = iconRect.centerY() - (avatarText.ascent() + avatarText.descent()) / 2f
                    canvas.drawText(initial, iconRect.centerX(), base, avatarText)
                }
                val label = TextUtils.ellipsize(
                    app.label, labelPaint, (m.cellWidth - 10f).coerceAtLeast(24f), TextUtils.TruncateAt.END,
                ).toString()
                val labelBase = iconRect.bottom + gap + m.labelTextSize * 0.92f
                canvas.drawText(label, cellLeft + m.cellWidth / 2f, labelBase, labelPaint)
            }
        }

        // 底部分页栏：上一页 / 第 x / y 页 / 下一页；只有一页时不显示翻页按钮。
        if (pageCount > 1) {
            drawPageButton(canvas, m, DexLockAppDrawerLayout.prevBox(m), forward = false, enabled = safePage > 0, fill, line)
            drawPageButton(canvas, m, DexLockAppDrawerLayout.nextBox(m), forward = true, enabled = safePage < pageCount - 1, fill, line)
            message.color = 0xD9FFFFFF.toInt()
            message.textSize = (m.footerHeight * 0.30f).coerceIn(14f, 20f)
            val text = "第 ${safePage + 1} / $pageCount 页"
            val cy = m.height - m.footerHeight / 2f
            val base = cy - (message.ascent() + message.descent()) / 2f
            canvas.drawText(text, m.width / 2f, base, message)
            message.color = 0x70FFFFFF.toInt()
            message.textSize = (m.footerHeight * 0.24f).coerceIn(11f, 16f)
            message.textAlign = Paint.Align.LEFT
            canvas.drawText("左右滑动翻页", m.marginX.toFloat(), base, message)
            message.textAlign = Paint.Align.RIGHT
            canvas.drawText("点图标打开", (m.width - m.marginX).toFloat(), base, message)
            message.textAlign = Paint.Align.CENTER
        }
        return bitmap
    }

    private fun drawCentered(
        canvas: Canvas,
        m: DexLockAppDrawerLayout.Metrics,
        text: String,
        paint: TextPaint,
    ) {
        val cy = m.gridTop + (m.height - m.gridTop - m.footerHeight) / 2f
        val base = cy - (paint.ascent() + paint.descent()) / 2f
        canvas.drawText(text, m.width / 2f, base, paint)
    }

    private fun drawPageButton(
        canvas: Canvas,
        m: DexLockAppDrawerLayout.Metrics,
        box: DexLockAppDrawerLayout.Box,
        forward: Boolean,
        enabled: Boolean,
        fill: Paint,
        line: Paint,
    ) {
        fill.color = if (enabled) 0x26FFFFFF else 0x0FFFFFFF
        canvas.drawRoundRect(box.left, box.top, box.right, box.bottom, 12f, 12f, fill)
        line.color = if (enabled) 0xF0FFFFFF.toInt() else 0x48FFFFFF.toInt()
        val cx = (box.left + box.right) / 2f
        val cy = (box.top + box.bottom) / 2f
        val halfH = 9f
        val tip = if (forward) 4f else -4f
        canvas.drawLine(cx - tip, cy - halfH, cx + tip, cy, line)
        canvas.drawLine(cx + tip, cy, cx - tip, cy + halfH, line)
    }
}