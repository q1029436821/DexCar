package io.github.q1029436821.dexcar.carui

import android.app.Presentation
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.telephony.TelephonyManager
import android.text.format.DateFormat
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import io.github.q1029436821.dexcar.session.DexCarRepo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * 手机锁屏时在 DeX 虚拟屏顶部绘制的状态栏补位条。
 *
 * 车机是封闭 CarPlay 接收端，无法在车机侧叠加 UI，所以补位条必须画在手机虚拟屏里、
 * 随视频流一起编码。它使用 [Presentation] 直接挂到 DeX 显示，无触摸、无焦点、
 * 不修改系统状态栏，也不绕过安全锁屏；手机解锁且稳定后立刻收起，交还原生状态栏。
 */
internal object DexLockStatusBar {
    private const val TAG = "DexLockStatusBar"
    private const val RETRY_DELAY_MS = 1_500L
    private const val BAR_HEIGHT_DP = 26f

    private val main = Handler(Looper.getMainLooper())
    @Volatile private var desiredDisplayId = -1
    private var shownDisplayId = -1
    private var presentation: Presentation? = null
    private var retryScheduled = false
    private var lastFailureLogAt = 0L
    private var lastError: String? = null

    fun sync(app: Context, displayId: Int, visible: Boolean) {
        val want = if (visible && displayId > 0) displayId else -1
        if (desiredDisplayId == want) return
        desiredDisplayId = want
        main.post { reconcile(app.applicationContext) }
    }

    fun hide() {
        if (desiredDisplayId == -1) return
        desiredDisplayId = -1
        main.post { reconcile(null) }
    }

    private fun reconcile(app: Context?) {
        val want = desiredDisplayId
        if (want <= 0 || app == null) {
            dismiss()
            return
        }
        if (shownDisplayId == want && presentation?.isShowing == true) return
        dismiss()
        try {
            val display = app.getSystemService(DisplayManager::class.java)?.getDisplay(want)
                ?: error("display=$want unavailable")
            if (!display.isValid) error("display=$want invalid")
            val next = LockBarPresentation(app, display)
            next.show()
            presentation = next
            shownDisplayId = want
            lastError = null
            DexCarRepo.log("CARUI: lock_status_bar show display=$want")
        } catch (t: Throwable) {
            presentation = null
            shownDisplayId = -1
            val message = "${t.javaClass.simpleName}: ${t.message.orEmpty().take(120)}"
            val now = SystemClock.elapsedRealtime()
            if (message != lastError || now - lastFailureLogAt >= 10_000L) {
                lastError = message
                lastFailureLogAt = now
                DexCarRepo.log("CARUI: lock_status_bar show failed display=$want $message")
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
        val old = presentation
        presentation = null
        shownDisplayId = -1
        if (old != null) {
            runCatching { if (old.isShowing) old.dismiss() }
            DexCarRepo.log("CARUI: lock_status_bar hide")
        }
    }

    private class LockBarPresentation(app: Context, display: Display) : Presentation(app, display) {
        override fun onCreate(savedInstanceState: Bundle?) {
            super.onCreate(savedInstanceState)
            val w = window ?: return
            w.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.addFlags(
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
            )
            w.setGravity(Gravity.TOP or Gravity.START)
            val density = resources.displayMetrics.density
            val height = max(24, (BAR_HEIGHT_DP * density).roundToInt())
            w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, height)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                w.attributes = w.attributes.apply {
                    layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                }
            }
            setContentView(LockStatusBarView(context))
        }
    }

    private class LockStatusBarView(context: Context) : View(context) {
        private val density = resources.displayMetrics.density
        private val pad = 12f * density
        private val lockPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.4f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val timePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 15f * density
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }
        private val datePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(220, 255, 255, 255)
            textSize = 11.5f * density
            typeface = android.graphics.Typeface.create("sans-serif", android.graphics.Typeface.NORMAL)
        }
        private val smallPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(235, 255, 255, 255)
            textSize = 11f * density
            typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.NORMAL)
        }
        private val batteryPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.3f * density
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val wifiPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.STROKE
            strokeWidth = 1.6f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val dividerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(38, 255, 255, 255) }
        private val timeFormat = SimpleDateFormat(if (DateFormat.is24HourFormat(context)) "HH:mm" else "h:mm", Locale.getDefault())
        private val dateFormat = SimpleDateFormat("M月d日 EEE", Locale.getDefault())
        private val handler = Handler(Looper.getMainLooper())
        private var batteryPct = -1
        private var charging = false
        private var wifiConnected = false
        private var mobileLevel = -1
        private var mobileLabel: String? = null
        private val tick = object : Runnable {
            override fun run() {
                refreshSystemState()
                invalidate()
                handler.postDelayed(this, 10_000L)
            }
        }
        private val batteryReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, intent: Intent?) {
                readBattery(intent)
                refreshNetworkState()
                invalidate()
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            updateBackground(h)
        }

        private fun updateBackground(h: Int) {
            bgPaint.shader = LinearGradient(
                0f, 0f, 0f, h.coerceAtLeast(1).toFloat(),
                intArrayOf(Color.argb(225, 12, 15, 21), Color.argb(190, 12, 15, 21)),
                null, Shader.TileMode.CLAMP,
            )
        }

        override fun onAttachedToWindow() {
            super.onAttachedToWindow()
            updateBackground(height)
            runCatching {
                context.registerReceiver(batteryReceiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }
            refreshSystemState()
            handler.removeCallbacks(tick)
            handler.post(tick)
        }

        override fun onDetachedFromWindow() {
            handler.removeCallbacks(tick)
            runCatching { context.unregisterReceiver(batteryReceiver) }
            super.onDetachedFromWindow()
        }

        private fun refreshSystemState() {
            val battery = runCatching {
                context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            }.getOrNull()
            if (battery != null) readBattery(battery)
            refreshNetworkState()
            contentDescription = buildString {
                append("时间 ${timeFormat.format(Date())} ${dateFormat.format(Date())}")
                if (batteryPct >= 0) append("，电量 $batteryPct%")
                if (wifiConnected) append("，Wi-Fi 已连接")
                mobileLabel?.let { append("，$it 移动网络") }
            }
        }

        private fun readBattery(intent: Intent?) {
            if (intent == null) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100).coerceAtLeast(1)
            if (level >= 0) batteryPct = (level * 100f / scale).roundToInt().coerceIn(0, 100)
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL ||
                intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        }

        private fun refreshNetworkState() {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            val caps = runCatching { cm?.getNetworkCapabilities(cm.activeNetwork) }.getOrNull()
            wifiConnected = caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
            val telephony = context.getSystemService(TelephonyManager::class.java)
            if (telephony == null) {
                mobileLevel = -1
                mobileLabel = null
                return
            }
            mobileLevel = runCatching { telephony.signalStrength?.level?.coerceIn(0, 4) }.getOrNull() ?: -1
            mobileLabel = runCatching {
                if (telephony.simState != TelephonyManager.SIM_STATE_READY) null else when (telephony.dataNetworkType) {
                    TelephonyManager.NETWORK_TYPE_NR -> "5G"
                    TelephonyManager.NETWORK_TYPE_LTE -> "4G"
                    TelephonyManager.NETWORK_TYPE_HSPAP, TelephonyManager.NETWORK_TYPE_HSPA,
                    TelephonyManager.NETWORK_TYPE_HSDPA, TelephonyManager.NETWORK_TYPE_UMTS -> "3G"
                    TelephonyManager.NETWORK_TYPE_EDGE -> "E"
                    TelephonyManager.NETWORK_TYPE_GPRS -> "G"
                    else -> null
                }
            }.getOrNull()
        }

        override fun onDraw(canvas: Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            canvas.drawRect(0f, 0f, w, h, bgPaint)
            canvas.drawRect(0f, h - max(1f, density * 0.5f), w, h, dividerPaint)
            val cy = h / 2f
            val now = Date()
            val time = timeFormat.format(now)
            val date = dateFormat.format(now)
            var x = pad
            drawLock(canvas, x, cy)
            x += 12f * density
            val timeBase = cy - (timePaint.ascent() + timePaint.descent()) / 2f
            canvas.drawText(time, x, timeBase, timePaint)
            x += timePaint.measureText(time) + 8f * density
            val dateBase = cy - (datePaint.ascent() + datePaint.descent()) / 2f
            canvas.drawText(date, x, dateBase, datePaint)

            var right = w - pad
            if (batteryPct >= 0) right = drawBattery(canvas, right, cy)
            if (mobileLevel >= 0) right = drawMobile(canvas, right, cy)
            if (wifiConnected) drawWifi(canvas, right, cy)
        }

        private fun drawLock(canvas: Canvas, left: Float, cy: Float) {
            val bodyW = 8f * density
            val bodyH = 6f * density
            val bodyLeft = left
            val bodyTop = cy - 1f * density
            val shackleR = 2.6f * density
            canvas.drawArc(
                RectF(left + bodyW / 2f - shackleR, bodyTop - shackleR * 1.8f,
                    left + bodyW / 2f + shackleR, bodyTop + shackleR * 0.4f),
                180f, 180f, false, lockPaint,
            )
            fillPaint.color = Color.WHITE
            canvas.drawRoundRect(RectF(bodyLeft, bodyTop, bodyLeft + bodyW, bodyTop + bodyH), 1.6f * density, 1.6f * density, fillPaint)
        }

        private fun drawBattery(canvas: Canvas, right: Float, cy: Float): Float {
            val pct = batteryPct.coerceIn(0, 100)
            val text = "$pct%"
            val textW = smallPaint.measureText(text)
            val textBase = cy - (smallPaint.ascent() + smallPaint.descent()) / 2f
            canvas.drawText(text, right - textW, textBase, smallPaint)
            val iconW = 22f * density
            val iconH = 11f * density
            val iconRight = right - textW - 5f * density
            val iconLeft = iconRight - iconW
            val top = cy - iconH / 2f
            val body = RectF(iconLeft, top, iconRight, top + iconH)
            val radius = 2.2f * density
            batteryPaint.color = if (pct <= 15) Color.rgb(255, 110, 110) else Color.WHITE
            canvas.drawRoundRect(body, radius, radius, batteryPaint)
            val nub = RectF(iconRight + density * 0.6f, cy - iconH * 0.22f, iconRight + density * 2.2f, cy + iconH * 0.22f)
            fillPaint.color = batteryPaint.color
            canvas.drawRoundRect(nub, density * 0.6f, density * 0.6f, fillPaint)
            val inset = 2f * density
            val fillW = (iconW - inset * 2f) * pct / 100f
            if (fillW > 0f) {
                canvas.drawRoundRect(RectF(iconLeft + inset, top + inset, iconLeft + inset + fillW, top + iconH - inset),
                    density, density, fillPaint)
            }
            if (charging) {
                val cx = iconLeft + iconW / 2f
                val bolt = Path().apply {
                    moveTo(cx + 1.5f * density, cy - 4.5f * density)
                    lineTo(cx - 2.2f * density, cy + 0.2f * density)
                    lineTo(cx - 0.2f * density, cy + 0.2f * density)
                    lineTo(cx - 1.2f * density, cy + 4.5f * density)
                    lineTo(cx + 2.5f * density, cy - 1f * density)
                    lineTo(cx + 0.4f * density, cy - 1f * density)
                    close()
                }
                fillPaint.color = Color.rgb(12, 15, 21)
                canvas.drawPath(bolt, fillPaint)
            }
            return iconLeft
        }

        private fun drawMobile(canvas: Canvas, right: Float, cy: Float): Float {
            var cursor = right
            val label = mobileLabel
            val barW = 2.6f * density
            val gap = 1.8f * density
            val barsW = barW * 4 + gap * 3
            if (label != null) {
                val labelW = smallPaint.measureText(label)
                val base = cy - (smallPaint.ascent() + smallPaint.descent()) / 2f
                cursor -= labelW
                canvas.drawText(label, cursor, base, smallPaint)
                cursor -= 3f * density
            }
            cursor -= barsW
            val level = mobileLevel.coerceIn(0, 4)
            val maxH = 12f * density
            for (i in 0 until 4) {
                val bh = (3.2f + i * 3f) * density
                val left = cursor + i * (barW + gap)
                barPaint.color = if (i < level) Color.WHITE else Color.argb(85, 255, 255, 255)
                canvas.drawRoundRect(RectF(left, cy + maxH / 2f - min(bh, maxH), left + barW, cy + maxH / 2f),
                    barW / 2f, barW / 2f, barPaint)
            }
            return cursor
        }

        private fun drawWifi(canvas: Canvas, right: Float, cy: Float) {
            val cx = right - 9f * density
            val bottom = cy + 5.5f * density
            for (r in floatArrayOf(4.5f * density, 8.5f * density, 12.5f * density)) {
                canvas.drawArc(RectF(cx - r, bottom - r, cx + r, bottom + r), 225f, 90f, false, wifiPaint)
            }
            fillPaint.color = Color.WHITE
            canvas.drawCircle(cx, bottom, 1.5f * density, fillPaint)
        }
    }
}
