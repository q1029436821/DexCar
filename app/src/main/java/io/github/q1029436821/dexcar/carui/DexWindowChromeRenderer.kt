package io.github.q1029436821.dexcar.carui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.text.TextPaint
import android.text.TextUtils

/** 自绘自由窗口标题栏（拖动区 + 应用名 + 全屏/窗口按钮），输出一张宽×标题栏高的位图。 */
internal object DexWindowChromeRenderer {

    fun render(
        widthPx: Int,
        titleHeight: Int,
        label: String,
        maximized: Boolean,
    ): Bitmap {
        val w = widthPx.coerceAtLeast(160)
        val h = titleHeight.coerceAtLeast(30)
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)

        // 非最大化时只把顶部两角做成圆角，底部与窗口内容平齐；最大化要铺满整屏，顶部两角必须方角，否则漏出壁纸。
        val radius = minOf(h * 0.56f, 24f)
        canvas.save()
        if (!maximized) {
            val clip = Path().apply {
                addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat() + radius), radius, radius, Path.Direction.CW)
            }
            canvas.clipPath(clip)
        }

        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, h.toFloat(),
                0xFF2B2E35.toInt(), 0xFF1C1E23.toInt(), Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bg)

        // 顶部一条很淡的高光描边，避免标题栏和深色应用背景糊成一块。
        val edge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.2f
            color = 0x33FFFFFF
        }
        val inset = 1f
        val edgeInset = if (maximized) inset else inset + radius * 0.4f
        canvas.drawLine(edgeInset, inset, w - edgeInset, inset, edge)

        // 左侧拖动把手（三排小点）。
        val grip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x99D9DEE8.toInt() }
        val dot = maxOf(1.6f, h * 0.045f)
        val gap = h * 0.145f
        val gx = h * 0.30f
        val cy = h / 2f
        for (col in -1..1) {
            for (row in -1..1) {
                canvas.drawCircle(gx + col * gap, cy + row * gap, dot, grip)
            }
        }

        // 右侧三个按钮：全屏/窗口胶囊（左）、最小化到任务栏（中）、关闭（右）。
        val visual = DexDisplayState.WindowBounds(0, 0, w, h)
        val btn = DexWindowChromeLayout.maxButtonBounds(visual, h)
        val minBtn = DexWindowChromeLayout.minButtonBounds(visual, h)
        val closeBtn = DexWindowChromeLayout.closeButtonBounds(visual, h)
        val btnPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FFFFFF }
        val btnEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = 0x40FFFFFF
        }
        val btnRect = RectF(btn.left.toFloat(), btn.top.toFloat(), btn.right.toFloat(), btn.bottom.toFloat())
        canvas.drawRoundRect(btnRect, btnRect.height() / 2f, btnRect.height() / 2f, btnPaint)
        canvas.drawRoundRect(btnRect, btnRect.height() / 2f, btnRect.height() / 2f, btnEdge)

        val buttonText = if (maximized) "窗口" else "全屏"
        val textPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFF2F4F8.toInt()
            textSize = h * 0.36f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val textW = textPaint.measureText(buttonText)
        val iconSize = h * 0.34f
        val gapIconText = h * 0.12f
        val total = iconSize + gapIconText + textW
        val startX = btnRect.centerX() - total / 2f
        val iconCy = btnRect.centerY()
        drawButtonIcon(canvas, startX + iconSize / 2f, iconCy, iconSize, maximized, textPaint)
        val fm = textPaint.fontMetrics
        val baseline = iconCy - (fm.ascent + fm.descent) / 2f
        canvas.drawText(buttonText, startX + iconSize + gapIconText, baseline, textPaint)

        // 最小化按钮（横线图标）。
        val minRect = RectF(minBtn.left.toFloat(), minBtn.top.toFloat(), minBtn.right.toFloat(), minBtn.bottom.toFloat())
        canvas.drawRoundRect(minRect, minRect.height() * 0.28f, minRect.height() * 0.28f, btnPaint)
        canvas.drawRoundRect(minRect, minRect.height() * 0.28f, minRect.height() * 0.28f, btnEdge)
        val iconStroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = maxOf(1.8f, h * 0.07f)
            strokeCap = Paint.Cap.ROUND
            color = 0xFFF2F4F8.toInt()
        }
        val minHalf = h * 0.17f
        canvas.drawLine(
            minRect.centerX() - minHalf, minRect.centerY(),
            minRect.centerX() + minHalf, minRect.centerY(),
            iconStroke,
        )

        // 关闭按钮（浅红底 + × 图标）。
        val closeRect = RectF(closeBtn.left.toFloat(), closeBtn.top.toFloat(), closeBtn.right.toFloat(), closeBtn.bottom.toFloat())
        val closeFill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FF5F57 }
        val closeEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f
            color = 0x6EFF8A80
        }
        canvas.drawRoundRect(closeRect, closeRect.height() * 0.28f, closeRect.height() * 0.28f, closeFill)
        canvas.drawRoundRect(closeRect, closeRect.height() * 0.28f, closeRect.height() * 0.28f, closeEdge)
        val cross = h * 0.13f
        canvas.drawLine(
            closeRect.centerX() - cross, closeRect.centerY() - cross,
            closeRect.centerX() + cross, closeRect.centerY() + cross,
            iconStroke,
        )
        canvas.drawLine(
            closeRect.centerX() + cross, closeRect.centerY() - cross,
            closeRect.centerX() - cross, closeRect.centerY() + cross,
            iconStroke,
        )

        // 应用名，放不下时省略，绝不压到按钮上。
        val labelPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE4E8EE.toInt()
            textSize = h * 0.37f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        }
        val labelX = h * 0.56f
        val labelMaxW = (minBtn.left - labelX - h * 0.18f).coerceAtLeast(0f)
        if (labelMaxW > 12f) {
            val shown = TextUtils.ellipsize(
                label.ifBlank { "窗口" }, labelPaint, labelMaxW, TextUtils.TruncateAt.END,
            ).toString()
            val lfm = labelPaint.fontMetrics
            canvas.drawText(shown, labelX, cy - (lfm.ascent + lfm.descent) / 2f, labelPaint)
        }
        canvas.restore()
        return bitmap
    }

    private fun drawButtonIcon(
        canvas: Canvas,
        cx: Float,
        cy: Float,
        size: Float,
        maximized: Boolean,
        paint: Paint,
    ) {
        val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = maxOf(1.6f, size * 0.11f)
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
            color = 0xFFF2F4F8.toInt()
        }
        val half = size / 2f
        if (!maximized) {
            // 全屏图标：四个向外的角。
            val arm = size * 0.34f
            val l = cx - half; val r = cx + half; val t = cy - half; val b = cy + half
            canvas.drawLine(l, t, l + arm, t, stroke)
            canvas.drawLine(l, t, l, t + arm, stroke)
            canvas.drawLine(r, t, r - arm, t, stroke)
            canvas.drawLine(r, t, r, t + arm, stroke)
            canvas.drawLine(l, b, l + arm, b, stroke)
            canvas.drawLine(l, b, l, b - arm, stroke)
            canvas.drawLine(r, b, r - arm, b, stroke)
            canvas.drawLine(r, b, r, b - arm, stroke)
        } else {
            // 窗口图标：两个错开的方框。
            val small = size * 0.62f
            val back = RectF(cx - half, cy - half, cx - half + small, cy - half + small)
            val front = RectF(cx + half - small, cy + half - small, cx + half, cy + half)
            canvas.drawRoundRect(back, 1.5f, 1.5f, stroke)
            canvas.drawRoundRect(front, 1.5f, 1.5f, stroke)
        }
    }
}