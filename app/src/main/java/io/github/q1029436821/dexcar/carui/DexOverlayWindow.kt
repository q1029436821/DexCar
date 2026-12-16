package io.github.q1029436821.dexcar.carui

import android.app.Presentation
import android.app.WallpaperManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import android.text.TextUtils
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import io.github.q1029436821.dexcar.shizuku.shellQuote
import io.github.q1029436821.dexcar.spike.SpikeShell
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.Collator
import java.time.LocalDate
import java.time.LocalTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * The DeX floating control layer.
 *
 * It is deliberately a [Presentation], not a normal overlay window:
 * - it targets the DeX virtual display directly;
 * - it does not need SYSTEM_ALERT_WINDOW;
 * - it stays above DeX app windows while remaining non-focusable.
 *
 * App windows themselves are still DeX freeform tasks. This layer only launches
 * them with explicit freeform bounds and supplies the always-available controls.
 */
internal object DexOverlayState {
    @Volatile
    private var bounds: Rect? = null

    /**
     * DeX 桌面是否在最前。桌面背景不是普通应用窗口，鼠标右键注入它不一定接；
     * 桌面长按应保留成原生长按，交给 One UI 弹自己的壁纸/桌面菜单。
     */
    @Volatile
    var desktopVisible: Boolean = true
        private set

    fun setDesktopVisible(value: Boolean) {
        desktopVisible = value
    }

    fun update(rect: Rect?) {
        bounds = rect?.let { Rect(it) }
    }

    /** Used by CarUiCaster to keep long-press-to-right-click away from our own panel. */
    fun contains(x: Float, y: Float): Boolean = bounds?.contains(x.toInt(), y.toInt()) == true
}

internal class DexOverlayWindow(
    private val appContext: Context,
    private val displayId: Int,
) {
    private val displayManager = appContext.getSystemService(android.hardware.display.DisplayManager::class.java)
    private val display = requireNotNull(displayManager?.getDisplay(displayId)) {
        "DeX display $displayId is gone"
    }
    // 必须用副屏的 density，而不是手机主屏：DeX 画布通常按 1080P/240dpi 建屏，
    // 主屏 420dpi 会让 dp 尺寸整体放大一圈。
    private val displayContext = appContext.createDisplayContext(display)
    private val density = displayContext.resources.displayMetrics.density
    private val presentation = Presentation(
        displayContext,
        display,
        android.R.style.Theme_DeviceDefault_NoActionBar,
    )
    private val scope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + CoroutineExceptionHandler { _, t ->
            DexCarRepo.log("DEX-OVERLAY: coroutine ${t.javaClass.simpleName}: ${t.message}")
        },
    )
    private val handler = Handler(Looper.getMainLooper())
    private val prefs = appContext.getSharedPreferences("dex_overlay", Context.MODE_PRIVATE)

    private val screenWidth: Int
    private val screenHeight: Int
    private val panelWidth: Int
    private val bubbleSize = dp(58)
    private val root = FrameLayout(displayContext)
    private val panel = LinearLayout(displayContext)
    private val bubble = TextView(displayContext)
    private val mainContent = LinearLayout(displayContext)
    private val appDrawer = LinearLayout(displayContext)
    private val appGrid = GridLayout(displayContext)
    private val appScroll = ScrollView(displayContext)
    private val statusView = TextView(displayContext)
    private val clockView = TextView(displayContext)
    private val dateView = TextView(displayContext)
    private val musicTitle = TextView(displayContext)
    private val musicArtist = TextView(displayContext)
    private val musicArt = ImageView(displayContext)
    private val musicFallback = TextView(displayContext)
    private val playButton = ImageView(displayContext)
    private val appLoading = TextView(displayContext)

    private var expanded = true
    private var appMode = false
    private var appsLoaded = false
    private var panelX = 0
    private var panelY = 0

    init {
        val size = Point()
        @Suppress("DEPRECATION")
        display.getRealSize(size)
        screenWidth = size.x.coerceAtLeast(dp(640))
        screenHeight = size.y.coerceAtLeast(dp(480))
        panelWidth = min(dp(390), (screenWidth * 0.42f).roundToInt()).coerceAtLeast(dp(300))
        panelX = prefs.getInt("x", screenWidth - panelWidth - dp(24))
        panelY = prefs.getInt("y", dp(52)).coerceAtLeast(dp(16))
        expanded = prefs.getBoolean("expanded", true)

        root.clipChildren = false
        root.clipToPadding = false
        root.setBackgroundColor(Color.TRANSPARENT)

        panel.orientation = LinearLayout.VERTICAL
        panel.setPadding(dp(14), dp(10), dp(14), dp(12))
        panel.background = rounded(dpColor(0xF20A0B0D.toInt()), dp(14), dpColor(0xFF24262B.toInt()))
        panel.elevation = dp(14).toFloat()

        buildPanel()
        buildBubble()

        root.addView(panel, FrameLayout.LayoutParams(panelWidth, ViewGroup.LayoutParams.WRAP_CONTENT))
        root.addView(bubble, FrameLayout.LayoutParams(bubbleSize, bubbleSize))
        presentation.setContentView(root)
        presentation.setCancelable(false)
        presentation.setCanceledOnTouchOutside(false)
        // 应用抽屉展开后窗口会从 ~542px 长到 ~845px；只在打开时按旧高度夹一次会超出屏幕底部。
        root.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (!expanded) return@addOnLayoutChangeListener
            val measured = root.height
            if (measured <= 0) return@addOnLayoutChangeListener
            val maxY = max(dp(8), screenHeight - measured - dp(8))
            if (panelY > maxY) {
                panelY = maxY
                val window = presentation.window ?: return@addOnLayoutChangeListener
                val latest = window.attributes
                latest.y = panelY
                window.attributes = latest
            }
        }
        setExpanded(expanded)
    }

    fun show() {
        try {
            configureWindow()
            presentation.show()
            configureWindow()
            observeMusic()
            startTicker()
            startDesktopTracker()
            loadApps()
            DexCarRepo.log("DEX-OVERLAY: shown display=$displayId ${screenWidth}x$screenHeight panel=$panelWidth")
        } catch (t: Throwable) {
            DexCarRepo.log("DEX-OVERLAY: show failed display=$displayId ${t.javaClass.simpleName}: ${t.message}")
            dismiss()
        }
    }

    /** 跟随 DeX 顶部任务，判断当前是不是桌面；桌面长按要保留给 One UI。 */
    private fun startDesktopTracker() {
        scope.launch(Dispatchers.IO) {
            while (true) {
                val top = DexWindowControl.topTask(displayId)
                if (top.packageName != null) {
                    val activity = top.activity.orEmpty()
                    val desktop = top.packageName == "com.sec.android.app.launcher" ||
                        activity.contains("SecondaryLauncher") ||
                        activity.contains("dexservice")
                    DexOverlayState.setDesktopVisible(desktop)
                }
                delay(2_500)
            }
        }
    }

    fun dismiss() {
        val close = {
            handler.removeCallbacksAndMessages(null)
            scope.cancel()
            DexOverlayState.update(null)
            runCatching { if (presentation.isShowing) presentation.dismiss() }
            Unit
        }
        if (Looper.myLooper() == Looper.getMainLooper()) close() else handler.post(close)
    }

    private fun configureWindow() {
        val window = presentation.window ?: return
        window.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        window.addFlags(
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        )
        window.setDimAmount(0f)
        applyWindowLayout()
    }

    private fun applyWindowLayout() {
        val window = presentation.window ?: return
        val width = if (expanded) panelWidth else bubbleSize
        val height = if (expanded) ViewGroup.LayoutParams.WRAP_CONTENT else bubbleSize
        val attrs = window.attributes
        attrs.width = width
        attrs.height = height
        attrs.gravity = Gravity.TOP or Gravity.START
        attrs.x = clampX(panelX, width)
        attrs.y = clampY(panelY, if (expanded) root.height.takeIf { it > 0 } ?: dp(360) else bubbleSize)
        window.attributes = attrs
        panelX = attrs.x
        panelY = attrs.y
        root.post {
            // WRAP_CONTENT 的高度要等第一帧测量后才知道；展开时若靠近底部，再抬回来。
            if (expanded) {
                val measured = root.height.takeIf { it > 0 } ?: 0
                if (measured > 0) {
                    val maxY = max(dp(8), screenHeight - measured - dp(8))
                    if (panelY > maxY) {
                        panelY = maxY
                        val latest = window.attributes
                        latest.y = panelY
                        window.attributes = latest
                    }
                }
            }
            updateOverlayBounds()
        }
    }

    private fun updateOverlayBounds() {
        if (!presentation.isShowing) return
        val window = presentation.window ?: return
        val width = if (expanded) panelWidth else bubbleSize
        val height = if (expanded) {
            root.height.takeIf { it > 0 } ?: panel.height.takeIf { it > 0 } ?: dp(360)
        } else bubbleSize
        DexOverlayState.update(Rect(window.attributes.x, window.attributes.y,
            window.attributes.x + width, window.attributes.y + height))
    }

    private fun clampX(value: Int, width: Int): Int =
        value.coerceIn(dp(8), max(dp(8), screenWidth - width - dp(8)))

    private fun clampY(value: Int, height: Int): Int =
        value.coerceIn(dp(8), max(dp(8), screenHeight - height - dp(8)))

    private fun buildPanel() {
        panel.addView(buildHeader())
        statusView.text = "自由窗口 · 可拖动"
        statusView.setTextColor(dpColor(0xFF8A8D96.toInt()))
        statusView.textSize = 10f
        statusView.setTypeface(Typeface.MONOSPACE)
        statusView.setPadding(dp(5), 0, 0, dp(7))
        panel.addView(statusView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        mainContent.orientation = LinearLayout.VERTICAL
        mainContent.addView(buildMusicRow())
        mainContent.addView(divider())
        mainContent.addView(buildClockRow())
        mainContent.addView(buildQuickRow())
        mainContent.addView(buildFooter())
        panel.addView(mainContent, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))

        appDrawer.orientation = LinearLayout.VERTICAL
        appDrawer.visibility = View.GONE
        appDrawer.addView(buildAppHeader())
        appScroll.isFillViewport = false
        appScroll.overScrollMode = View.OVER_SCROLL_NEVER
        appScroll.addView(appGrid, ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        appDrawer.addView(appScroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(330)))
        panel.addView(appDrawer, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
    }

    private fun buildHeader(): View {
        val row = LinearLayout(displayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val drag = TextView(displayContext).apply {
            text = "≡"
            setTextColor(dpColor(0xFF8A8D96.toInt()))
            textSize = 22f
            gravity = Gravity.CENTER
            setPadding(dp(2), 0, dp(9), dp(2))
            contentDescription = "拖动悬浮条"
            setOnTouchListener(DragTouch())
        }
        row.addView(drag, LinearLayout.LayoutParams(dp(30), dp(38)))
        val title = TextView(displayContext).apply {
            text = "DEXCAR"
            setTextColor(Color.WHITE)
            textSize = 15f
            letterSpacing = 0.18f
            setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
            maxLines = 1
        }
        row.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val dex = TextView(displayContext).apply {
            text = "DEX"
            setTextColor(dpColor(0xFFFF9F1C.toInt()))
            textSize = 10f
            typeface = Typeface.MONOSPACE
            gravity = Gravity.CENTER
            setPadding(dp(7), dp(2), dp(7), dp(2))
            background = rounded(dpColor(0x26FF9F1C), dp(5), dpColor(0x80FF9F1C.toInt()))
        }
        row.addView(dex, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(22)))
        val collapse = TextView(displayContext).apply {
            text = "—"
            setTextColor(dpColor(0xFFB9BCC4.toInt()))
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(dp(10), 0, dp(2), 0)
            contentDescription = "收起悬浮条"
            setOnClickListener { setExpanded(false) }
        }
        row.addView(collapse, LinearLayout.LayoutParams(dp(40), dp(38)))
        return row
    }

    private fun buildBubble() {
        bubble.text = "DC"
        bubble.setTextColor(dpColor(0xFF0A0A0C.toInt()))
        bubble.textSize = 13f
        bubble.setTypeface(bubble.typeface, Typeface.BOLD)
        bubble.gravity = Gravity.CENTER
        bubble.background = rounded(dpColor(0xFFFF9F1C.toInt()), bubbleSize / 2f, dpColor(0xFF24262B.toInt()))
        bubble.elevation = dp(12).toFloat()
        bubble.contentDescription = "打开 DexCar 悬浮控制条"
        bubble.visibility = View.GONE
        bubble.setOnTouchListener(BubbleTouch())
    }

    private fun buildMusicRow(): View {
        val row = LinearLayout(displayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(7), 0, dp(8))
        }
        val artWrap = FrameLayout(displayContext).apply {
            background = rounded(dpColor(0xFF15171B.toInt()), dp(8), dpColor(0xFF24262B.toInt()))
            clipToOutline = true
        }
        musicArt.scaleType = ImageView.ScaleType.CENTER_CROP
        musicArt.visibility = View.GONE
        artWrap.addView(musicArt, FrameLayout.LayoutParams(dp(48), dp(48)))
        musicFallback.text = "♪"
        musicFallback.setTextColor(dpColor(0xFFFF9F1C.toInt()))
        musicFallback.textSize = 23f
        musicFallback.gravity = Gravity.CENTER
        artWrap.addView(musicFallback, FrameLayout.LayoutParams(dp(48), dp(48)))
        row.addView(artWrap, LinearLayout.LayoutParams(dp(48), dp(48)))

        val textCol = LinearLayout(displayContext).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, dp(4), 0)
        }
        musicTitle.text = "音乐未连接"
        musicTitle.setTextColor(Color.WHITE)
        musicTitle.textSize = 13f
        musicTitle.setTypeface(musicTitle.typeface, Typeface.BOLD)
        musicTitle.maxLines = 1
        musicTitle.ellipsize = TextUtils.TruncateAt.END
        musicArtist.text = "在手机上播放音乐后自动显示"
        musicArtist.setTextColor(dpColor(0xFF8A8D96.toInt()))
        musicArtist.textSize = 10f
        musicArtist.maxLines = 1
        musicArtist.ellipsize = TextUtils.TruncateAt.END
        textCol.addView(musicTitle)
        textCol.addView(musicArtist)
        row.addView(textCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        row.addView(mediaButton(android.R.drawable.ic_media_previous, "上一首") {
            MusicBridge.previous()
        })
        configureMediaButton(playButton, android.R.drawable.ic_media_play, "播放或暂停") {
            MusicBridge.playPause()
        }
        row.addView(playButton, LinearLayout.LayoutParams(dp(38), dp(44)))
        row.addView(mediaButton(android.R.drawable.ic_media_next, "下一首") {
            MusicBridge.next()
        })
        return row
    }

    private fun mediaButton(icon: Int, description: String, onClick: () -> Unit): ImageView =
        ImageView(displayContext).also {
            configureMediaButton(it, icon, description, onClick)
        }

    private fun configureMediaButton(
        button: ImageView,
        icon: Int,
        description: String,
        onClick: () -> Unit,
    ) {
        button.setImageResource(icon)
        button.setColorFilter(Color.WHITE)
        button.scaleType = ImageView.ScaleType.CENTER
        button.setPadding(dp(8), dp(8), dp(8), dp(8))
        button.background = rounded(Color.TRANSPARENT, dp(8), Color.TRANSPARENT)
        button.contentDescription = description
        button.isClickable = true
        button.setOnClickListener { onClick() }
    }

    private fun buildClockRow(): View {
        val row = LinearLayout(displayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, dp(8))
        }
        val clockCol = LinearLayout(displayContext).apply {
            orientation = LinearLayout.VERTICAL
        }
        clockView.setTextColor(Color.WHITE)
        clockView.textSize = 30f
        clockView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD)
        clockView.letterSpacing = 0.04f
        dateView.setTextColor(dpColor(0xFF8A8D96.toInt()))
        dateView.textSize = 10f
        clockCol.addView(clockView)
        clockCol.addView(dateView)
        row.addView(clockCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        return row
    }

    private fun buildQuickRow(): View {
        val row = LinearLayout(displayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(3), 0, dp(3))
        }
        val actions = listOf(
            "导航" to { openMap() },
            "音乐" to { openMusic() },
            "电话" to { openDialer() },
            "应用" to { showApps(true) },
        )
        actions.forEachIndexed { index, (label, action) ->
            val chip = actionChip(label, action)
            val params = LinearLayout.LayoutParams(0, dp(46), 1f)
            if (index > 0) params.marginStart = dp(7)
            row.addView(chip, params)
        }
        return row
    }

    private fun buildFooter(): View {
        val row = LinearLayout(displayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, dp(8), 0, 0)
        }
        val actions = listOf(
            "返回" to { injectKey(android.view.KeyEvent.KEYCODE_BACK) },
            "桌面" to { injectKey(android.view.KeyEvent.KEYCODE_HOME) },
            "多任务" to { injectKey(android.view.KeyEvent.KEYCODE_APP_SWITCH) },
            "关闭" to { closeForeground() },
        )
        actions.forEachIndexed { index, (label, action) ->
            val chip = actionChip(label, action)
            val params = LinearLayout.LayoutParams(0, dp(40), 1f)
            if (index > 0) params.marginStart = dp(7)
            row.addView(chip, params)
        }
        return row
    }

    private fun buildAppHeader(): View {
        val row = LinearLayout(displayContext).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(4), 0, dp(7))
        }
        val back = actionChip("‹  返回") { showApps(false) }
        row.addView(back, LinearLayout.LayoutParams(dp(76), dp(36)))
        val title = TextView(displayContext).apply {
            text = "所有应用"
            setTextColor(Color.WHITE)
            textSize = 14f
            setTypeface(typeface, Typeface.BOLD)
            gravity = Gravity.CENTER
        }
        row.addView(title, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val count = TextView(displayContext).apply {
            text = "自由窗口"
            setTextColor(dpColor(0xFF8A8D96.toInt()))
            textSize = 9f
            gravity = Gravity.END
        }
        row.addView(count, LinearLayout.LayoutParams(dp(70), ViewGroup.LayoutParams.WRAP_CONTENT))
        return row
    }

    private fun actionChip(label: String, onClick: () -> Unit): TextView =
        TextView(displayContext).apply {
            text = label
            setTextColor(dpColor(0xFFF4F4F5.toInt()))
            textSize = 11f
            gravity = Gravity.CENTER
            maxLines = 1
            background = rounded(dpColor(0xFF17181C.toInt()), dp(8), dpColor(0xFF24262B.toInt()))
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun divider(): View = View(displayContext).apply {
        setBackgroundColor(dpColor(0xFF24262B.toInt()))
        layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 1)
    }

    private fun showApps(show: Boolean) {
        appMode = show
        mainContent.visibility = if (show) View.GONE else View.VISIBLE
        appDrawer.visibility = if (show) View.VISIBLE else View.GONE
        if (show && !appsLoaded) loadApps()
        panel.post {
            if (expanded) applyWindowLayout()
            updateOverlayBounds()
        }
    }

    private fun loadApps() {
        if (appsLoaded) return
        appGrid.removeAllViews()
        appLoading.text = "正在读取应用…"
        appLoading.setTextColor(dpColor(0xFF8A8D96.toInt()))
        appLoading.textSize = 11f
        appGrid.addView(appLoading, GridLayout.LayoutParams().apply {
            width = panelWidth - dp(26)
            height = dp(40)
        })
        scope.launch {
            val apps = runCatching {
                withContext(Dispatchers.IO) { DexAppLauncher.loadApps(appContext) }
            }.getOrElse {
                DexCarRepo.log("DEX-OVERLAY: loadApps failed ${it.javaClass.simpleName}: ${it.message}")
                emptyList()
            }
            appsLoaded = true
            runCatching { renderApps(apps) }.onFailure {
                DexCarRepo.log("DEX-OVERLAY: renderApps failed ${it.javaClass.simpleName}: ${it.message}")
            }
        }
    }

    private fun renderApps(apps: List<DexAppLauncher.AppEntry>) {
        appGrid.removeAllViews()
        if (apps.isEmpty()) {
            appLoading.text = "没有找到可启动的应用"
            appGrid.addView(appLoading, GridLayout.LayoutParams().apply {
                width = panelWidth - dp(26)
                height = dp(40)
            })
            return
        }
        appGrid.columnCount = 4
        val cell = max(dp(64), (panelWidth - dp(26) - dp(9)) / 4)
        apps.forEach { app ->
            val item = LinearLayout(displayContext).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(dp(2), dp(7), dp(2), dp(7))
                isClickable = true
                background = rounded(Color.TRANSPARENT, dp(10), Color.TRANSPARENT)
                setOnClickListener {
                    statusView.text = "正在打开 ${app.label}"
                    DexAppLauncher.launch(appContext, displayId, app)
                    setExpanded(false)
                }
            }
            val icon = ImageView(displayContext).apply {
                setImageDrawable(app.icon)
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            item.addView(icon, LinearLayout.LayoutParams(dp(38), dp(38)))
            val label = TextView(displayContext).apply {
                text = app.label
                setTextColor(dpColor(0xFFC9CCD3.toInt()))
                textSize = 10f
                gravity = Gravity.CENTER
                maxLines = 2
                ellipsize = TextUtils.TruncateAt.END
                setPadding(0, dp(5), 0, 0)
            }
            item.addView(label, LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            appGrid.addView(item, GridLayout.LayoutParams().apply {
                width = cell
                height = dp(86)
                setMargins(dp(1), dp(1), dp(1), dp(1))
            })
        }
    }

    private fun observeMusic() {
        scope.launch {
            MusicBridge.state.collectLatest { state ->
                if (state.available) {
                    musicTitle.text = state.title.ifBlank { state.appLabel.ifBlank { "正在播放" } }
                    musicArtist.text = state.artist.ifBlank { state.appLabel }
                    val art = state.albumArt
                    if (art != null) {
                        musicArt.setImageBitmap(art)
                        musicArt.visibility = View.VISIBLE
                        musicFallback.visibility = View.GONE
                    } else {
                        musicArt.visibility = View.GONE
                        musicFallback.visibility = View.VISIBLE
                    }
                    if (state.playing) playButton.setImageResource(android.R.drawable.ic_media_pause)
                    else playButton.setImageResource(android.R.drawable.ic_media_play)
                } else {
                    musicTitle.text = "音乐未连接"
                    musicArtist.text = "在手机上播放音乐后自动显示"
                    musicArt.visibility = View.GONE
                    musicFallback.visibility = View.VISIBLE
                    playButton.setImageResource(android.R.drawable.ic_media_play)
                }
            }
        }
    }

    private fun startTicker() {
        val runnable = object : Runnable {
            override fun run() {
                clockView.text = LocalTime.now().format(DateTimeFormatter.ofPattern("HH:mm"))
                val battery = batteryPercent()
                dateView.text = LocalDate.now().format(
                    DateTimeFormatter.ofPattern("M月d日 EEEE", Locale.CHINA),
                ) + if (battery != null) "  ·  $battery%" else ""
                handler.postDelayed(this, 1_000L)
            }
        }
        handler.post(runnable)
    }

    private fun batteryPercent(): Int? = runCatching {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        if (level >= 0 && scale > 0) level * 100 / scale else null
    }.getOrNull()

    private fun openMap() {
        val provider = MapApps.selected(appContext)
        if (provider == null) {
            statusView.text = MapApps.INSTALL_HINT
            return
        }
        statusView.text = "正在打开 ${provider.label}"
        DexAppLauncher.launchPackage(appContext, displayId, provider.packageName)
        setExpanded(false)
    }

    private fun openMusic() {
        val pkg = MusicBridge.preferredPlayer.value
            ?: MusicBridge.state.value.packageName.takeIf { it.isNotBlank() }
            ?: MusicApps.installed(appContext).firstOrNull()?.packageName
        if (pkg == null) {
            statusView.text = "没有找到音乐应用"
            return
        }
        statusView.text = "正在打开音乐"
        DexAppLauncher.launchPackage(appContext, displayId, pkg)
        setExpanded(false)
    }

    private fun openDialer() {
        statusView.text = "正在打开电话"
        DexAppLauncher.launchDialer(appContext, displayId)
        setExpanded(false)
    }

    private fun injectKey(keyCode: Int) {
        if (keyCode == android.view.KeyEvent.KEYCODE_HOME) {
            DexAppLauncher.launchSamsungDesktop(appContext, displayId)
            statusView.text = "已回到三星桌面"
            DexOverlayState.setDesktopVisible(true)
            return
        }
        scope.launch(Dispatchers.IO) {
            // 正确语法是 `input [-d DISPLAY_ID] keyevent KEYCODE`；
            // 之前写成 `keyevent --display ...`，input 解析失败，所以主页/多任务没反应。
            val shell = runCatching {
                ShizukuTools.exec("input -d $displayId keyevent $keyCode", 4_000)
            }.getOrNull()
            if (shell?.ok == true) {
                DexCarRepo.log("DEX-OVERLAY: key=$keyCode shell=OK display=$displayId")
            } else {
                val fallback = runCatching { SpikeShell.consoleKey(displayId, keyCode, 0) }.getOrNull()
                DexCarRepo.log(
                    "DEX-OVERLAY: key=$keyCode shell=${shell?.code} err=${shell?.err?.take(100)} fallback=$fallback",
                )
            }
        }
    }

    private fun closeForeground() {
        statusView.text = "正在关闭当前应用"
        scope.launch(Dispatchers.IO) {
            val result = DexWindowControl.closeForeground(appContext, displayId)
            DexOverlayState.setDesktopVisible(true)
            DexCarRepo.log("DEX-OVERLAY: close display=$displayId $result")
            withContext(Dispatchers.Main) { statusView.text = "已关闭 · 可继续打开应用" }
        }
    }

    private fun setExpanded(value: Boolean) {
        expanded = value
        panel.visibility = if (value) View.VISIBLE else View.GONE
        bubble.visibility = if (value) View.GONE else View.VISIBLE
        prefs.edit().putBoolean("expanded", value).apply()
        if (presentation.isShowing) {
            applyWindowLayout()
            panel.post { updateOverlayBounds() }
        }
    }

    private inner class DragTouch : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false
        private val slop = ViewConfiguration.get(displayContext).scaledTouchSlop

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = panelX
                    startY = panelY
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop) moved = true
                    panelX = clampX(startX + dx, if (expanded) panelWidth else bubbleSize)
                    panelY = clampY(startY + dy, if (expanded) root.height else bubbleSize)
                    applyWindowLayout()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (moved) {
                        prefs.edit().putInt("x", panelX).putInt("y", panelY).apply()
                        updateOverlayBounds()
                    }
                }
            }
            return true
        }
    }

    private inner class BubbleTouch : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var moved = false
        private val slop = ViewConfiguration.get(displayContext).scaledTouchSlop

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = panelX
                    startY = panelY
                    moved = false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = (event.rawX - downRawX).roundToInt()
                    val dy = (event.rawY - downRawY).roundToInt()
                    if (kotlin.math.abs(dx) > slop || kotlin.math.abs(dy) > slop) moved = true
                    panelX = clampX(startX + dx, bubbleSize)
                    panelY = clampY(startY + dy, bubbleSize)
                    applyWindowLayout()
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved) setExpanded(true)
                    else {
                        prefs.edit().putInt("x", panelX).putInt("y", panelY).apply()
                        updateOverlayBounds()
                    }
                }
                MotionEvent.ACTION_CANCEL -> Unit
            }
            return true
        }
    }

    private fun rounded(color: Int, radius: Float, stroke: Int = Color.TRANSPARENT): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radius
            setColor(color)
            if (stroke != Color.TRANSPARENT) setStroke(dp(1), stroke)
        }

    private fun rounded(color: Int, radius: Int, stroke: Int = Color.TRANSPARENT): GradientDrawable =
        rounded(color, radius.toFloat(), stroke)

    private fun dpColor(color: Int): Int = color

    private fun dp(value: Int): Int = (value * density).roundToInt()
}

internal object DexAppLauncher {
    private const val DESKTOP_PACKAGE = "io.github.q1029436821.dexcar"
    data class AppEntry(
        val packageName: String,
        val label: String,
        val icon: Drawable,
        val component: android.content.ComponentName?,
    )

    private val WEATHER_PACKAGES = listOf(
        "com.sec.android.daemonapp",
        "com.samsung.android.weather",
        "com.sec.android.app.weather",
        "com.miui.weather2",
        "com.coloros.weather2",
        "com.huawei.weather",
        "com.weather.forecast",
    )

    fun loadApps(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        @Suppress("DEPRECATION")
        val resolved = pm.queryIntentActivities(intent, 0)
        val collator = Collator.getInstance(Locale.CHINA)
        return resolved.asSequence()
            .mapNotNull { info ->
                runCatching {
                    val activity = info.activityInfo ?: return@runCatching null
                    if (activity.packageName == context.packageName) return@runCatching null
                    val label = info.loadLabel(pm).toString().ifBlank { activity.packageName }
                    AppEntry(
                        packageName = activity.packageName,
                        label = label,
                        icon = info.loadIcon(pm),
                        component = android.content.ComponentName(activity.packageName, activity.name),
                    )
                }.getOrNull()
            }
            .distinctBy { it.packageName }
            .sortedWith { a, b -> collator.compare(a.label, b.label) }
            .take(200)
            .toList()
    }

    fun weatherPackage(context: Context): String? =
        WEATHER_PACKAGES.firstOrNull { pkg ->
            runCatching { context.packageManager.getApplicationInfo(pkg, 0).enabled }.getOrDefault(false) &&
                context.packageManager.getLaunchIntentForPackage(pkg) != null
        }

    fun launch(context: Context, displayId: Int, app: AppEntry) {
        val component = app.component
        if (component == null) {
            launchPackage(context, displayId, app.packageName)
            return
        }
        launchOnWorker("DEX-OVERLAY launch ${app.label}") {
            launchComponent(context, displayId, component, freeform = true)
        }
    }

    fun launchPackage(context: Context, displayId: Int, packageName: String) {
        val component = runCatching {
            context.packageManager.getLaunchIntentForPackage(packageName)?.component
        }.getOrNull()
        if (component == null) {
            DexCarRepo.log("DEX-OVERLAY: no launcher for $packageName")
            return
        }
        launchOnWorker("DEX-OVERLAY launch $packageName") {
            launchComponent(context, displayId, component, freeform = true)
        }
    }

    fun launchSamsungDesktop(context: Context, displayId: Int) {
        launchOnWorker("DEX-SAMSUNG-HOME launch") {
            val result = runCatching {
                ShizukuTools.exec(
                    "am start -a android.intent.action.MAIN " +
                        "-c android.intent.category.SECONDARY_HOME " +
                        "-n com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher " +
                        "--display $displayId",
                    10_000,
                )
            }.getOrNull()
            DexCarRepo.log(
                "DEX-OVERLAY: samsung-home display=$displayId exit=${result?.code} " +
                    "err=${result?.err?.take(100)}",
            )
            if (result?.ok == true) DexOverlayState.setDesktopVisible(true)
        }
    }

    fun launchDialer(context: Context, displayId: Int) {
        val intent = Intent(Intent.ACTION_DIAL)
        val component = intent.resolveActivity(context.packageManager) ?: runCatching {
            context.getSystemService(android.telecom.TelecomManager::class.java)
                ?.defaultDialerPackage
                ?.let { pkg -> context.packageManager.getLaunchIntentForPackage(pkg)?.component }
        }.getOrNull()
        if (component == null) {
            DexCarRepo.log("DEX-OVERLAY: no dialer")
            return
        }
        launchOnWorker("DEX-OVERLAY dialer") {
            launchComponent(context, displayId, component, freeform = true)
        }
    }

    private fun launchOnWorker(label: String, block: suspend () -> Unit) {
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.SupervisorJob() + Dispatchers.IO).launch {
            try {
                block()
            } catch (t: Throwable) {
                DexCarRepo.log("$label failed ${t.javaClass.simpleName}: ${t.message}")
            }
        }
    }

    private suspend fun launchComponent(
        context: Context,
        displayId: Int,
        component: android.content.ComponentName,
        freeform: Boolean,
    ) {
        if (!ShizukuTools.isReady) {
            DexCarRepo.log("DEX-OVERLAY: Shizuku 未就绪，无法启动 ${component.flattenToShortString()}")
            return
        }
        val useFreeform = freeform
        val bounds = if (useFreeform) freeformBounds(context, displayId) else null
        // 车机上已经有这个应用的任务：直接拉到前台，绝不再建第二个任务，
        // 也不再 force-stop（那样会把用户刚才的界面杀掉重开）。
        val existingTask = if (freeform) DexWindowControl.findTask(displayId, component.packageName) else null
        if (existingTask != null && DexWindowControl.focusTask(existingTask)) {
            DexCarRepo.log("DEX-OVERLAY: reuse task=$existingTask ${component.packageName}")
            DexOverlayState.setDesktopVisible(false)
            if (bounds != null) {
                runCatching {
                    DexCarRepo.log(
                        "DEX-OVERLAY: reuse resize " +
                            DexWindowControl.resizeTopIfPackage(displayId, component.packageName, bounds),
                    )
                }
            }
            return
        }
        // 没有车机任务时才先结束手机上已有的同名任务，避免手机上的旧任务被拉过来。
        if (freeform && existingTask == null &&
            !component.packageName.startsWith("com.android.") &&
            component.packageName != "com.sec.android.app.launcher" &&
            !component.packageName.contains("dialer") &&
            !component.packageName.contains("telecom") &&
            !component.packageName.contains("incallui")
        ) {
            val stopped = runCatching {
                ShizukuTools.exec("am force-stop ${component.packageName}", 6_000)
            }.getOrNull()
            DexCarRepo.log(
                "DEX-OVERLAY: pre-stop ${component.packageName} exit=${stopped?.code} " +
                    "err=${stopped?.err?.take(100)}",
            )
            delay(180)
        }
        if (freeform) {
            // 每次启动前再补一次：部分 One UI 版本在 DeX 窗口模式切换后会重置该值。
            runCatching {
                ShizukuTools.exec("wm set-ignore-orientation-request -d $displayId true", 2_000)
            }
        }
        // 微信这类应用在自由窗口里会把手机端界面拉成小窗；车机上直接全屏，
        // 手机端如果被系统回退，也只是全屏，不会变形。
        // 全部应用走自由窗口：全屏任务在副屏上无法 resize，会被任务栏压住；
        // 自由窗口才能精确留出任务栏高度。
        // Android 16 / One UI 8 的 am start 不再支持 --bounds（会直接抛
        // IllegalArgumentException: Unknown option: --bounds）。这里先按自由窗口
        // 启动，再用 am task resize 把任务摆到车机左侧；--activity-multiple-task
        // 保证不会把手机上已有的同名任务直接拉到前台。
        val base = buildString {
            append("am start --display ").append(displayId)
            // EXCLUDE_FROM_RECENTS：车机上的任务不要出现在手机最近任务里，
            // 否则手机后台会看到“车机正在运行的软件”。
            if (useFreeform) {
                append(" --windowingMode 5 -f 0x10800000")
            } else if (freeform) {
                append(" --windowingMode 1 -f 0x10800000")
            }
            append(" -n ").append(shellQuote(component.flattenToShortString()))
        }
        var result = ShizukuTools.exec(base, 12_000)
        if (!result.ok && freeform) {
            DexCarRepo.log("DEX-OVERLAY: freeform launch failed, retry normal: ${result.err.take(160)}")
            result = ShizukuTools.exec(
                "am start --display $displayId -n ${shellQuote(component.flattenToShortString())}",
                12_000,
            )
        }
        DexCarRepo.log(
            "DEX-OVERLAY: start ${component.flattenToShortString()} display=$displayId " +
                "freeform=$freeform exit=${result.code} out=${result.out.take(160)} err=${result.err.take(120)}",
        )
        if (result.ok) DexOverlayState.setDesktopVisible(false)
        if (freeform) {
            // am start 返回成功不代表任务真的落在 display 上。若系统把任务留在了
            // 手机主屏（日志里的 Warning: current task has been brought to front），
            // 先 force-stop 该包，再在车机 display 上强制新建任务，最后 resize。
            delay(700)
            var top = DexWindowControl.topTask(displayId)
            if (top.packageName != component.packageName) {
                // 有些应用冷启动超过 700ms，再等一轮确认，避免把刚拉起的任务误杀。
                delay(800)
                top = DexWindowControl.topTask(displayId)
            }
            if (top.packageName != component.packageName) {
                DexCarRepo.log(
                    "DEX-OVERLAY: landed on wrong display=${top.packageName} " +
                        "(expected ${component.packageName}); force-stop and retry",
                )
                runCatching { ShizukuTools.exec("am force-stop ${component.packageName}", 6_000) }
                delay(300)
                val retry = ShizukuTools.exec(base, 12_000)
                DexCarRepo.log(
                    "DEX-OVERLAY: retry ${component.packageName} exit=${retry.code} " +
                        "out=${retry.out.take(120)} err=${retry.err.take(100)}",
                )
                delay(1_200)
                top = DexWindowControl.topTask(displayId)
            }
            if (top.packageName != component.packageName) {
                // 系统仍把任务留在手机主屏。强制结束它，绝不让手机端应用
                // 以车机窗口大小留在后台，造成微信等界面变形。
                runCatching { ShizukuTools.exec("am force-stop ${component.packageName}", 6_000) }
                DexCarRepo.log(
                    "DEX-OVERLAY: unsupported on car display=${component.packageName}; " +
                        "phone task stopped",
                )
                return
            }
            if (useFreeform && bounds != null) {
                val resized = DexWindowControl.resizeTopIfPackage(
                    displayId = displayId,
                    packageName = component.packageName,
                    bounds = bounds,
                )
                DexCarRepo.log(
                    "DEX-OVERLAY: resize ${component.packageName} top=${top.packageName} $resized",
                )
            } else {
                DexCarRepo.log("DEX-OVERLAY: fullscreen ${component.packageName} top=${top.packageName}")
            }
        }
    }

    private suspend fun freeformBounds(context: Context, displayId: Int): String? {
        val dm = context.getSystemService(android.hardware.display.DisplayManager::class.java) ?: return null
        val display = dm.getDisplay(displayId) ?: return null
        val size = Point()
        @Suppress("DEPRECATION")
        display.getRealSize(size)
        if (size.x <= 0 || size.y <= 0) return null
        // 应用窗口铺满车机屏宽度，向下留出 DeX 任务栏高度（任务栏常驻不隐藏），
        // 这样全屏应用不会被底部任务栏遮挡，也不会像之前只占左侧一小块。
        val taskbar = DexWindowControl.taskbarHeight(context, displayId)
        val left = 0
        val top = 0
        val right = size.x
        val bottom = (size.y - taskbar).coerceAtLeast((size.y / 2))
        DexCarRepo.log("DEX-OVERLAY: bounds display=$displayId ${size.x}x${size.y} taskbar=$taskbar")
        return "$left,$top,$right,$bottom"
    }

}
