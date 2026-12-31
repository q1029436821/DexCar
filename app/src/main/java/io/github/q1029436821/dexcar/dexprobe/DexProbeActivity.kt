package io.github.q1029436821.dexcar.dexprobe

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.widget.FrameLayout
import android.widget.TextView
import io.github.q1029436821.dexcar.carui.CarCallPopup
import io.github.q1029436821.dexcar.carui.CarTouchFrame
import io.github.q1029436821.dexcar.carui.DexCallOverlay
import io.github.q1029436821.dexcar.carui.DexDisplay
import io.github.q1029436821.dexcar.carui.DexDisplayState
import io.github.q1029436821.dexcar.carui.DexLockAppDrawer
import io.github.q1029436821.dexcar.carui.DexLockTaskbar
import io.github.q1029436821.dexcar.carui.DexWallpaperCompositor
import io.github.q1029436821.dexcar.carui.DexWindowChrome
import io.github.q1029436821.dexcar.carui.DexWindowChromeLayout
import io.github.q1029436821.dexcar.carui.DexWindowControl
import io.github.q1029436821.dexcar.spike.SpikeShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 最小 DeX 验证页：只做 Shizuku shell 建 VirtualDisplay + 启动 SecondaryLauncher。
 * 不接 CarPlay、不推流，SurfaceView 直接显示副屏内容，方便肉眼确认 DeX 是否起来。
 */
class DexProbeActivity : Activity(), SurfaceHolder.Callback {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var surfaceView: SurfaceView
    private lateinit var status: TextView
    private var displayId = -1
    private var wallpaperPath: String? = null
    private var testRightClick = false
    private var compositor: DexWallpaperCompositor? = null
    private var probeWidth = 1920
    private var probeHeight = 1080
    private var probeDpi = 280
    private var barHeightPx = 56
    private var watchJob: Job? = null
    private var lastTopTaskId: Int? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        probeWidth = intent.getIntExtra("w", 1920).takeIf { it > 0 } ?: 1920
        probeHeight = intent.getIntExtra("h", 1080).takeIf { it > 0 } ?: 1080
        probeDpi = intent.getIntExtra("dpi", 280).takeIf { it > 0 } ?: 280
        val root = FrameLayout(this)
        surfaceView = SurfaceView(this)
        root.addView(surfaceView, FrameLayout.LayoutParams(-1, -1))
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            setBackgroundColor(0x99000000.toInt())
            textSize = 12f
            setPadding(18, 18, 18, 18)
            gravity = Gravity.TOP or Gravity.START
            text = "DexProbe: waiting for surface…"
        }
        // 放右上角：DeX 桌面图标在左上角，诊断文字不能盖住它们。
        val statusParams = FrameLayout.LayoutParams(
            (resources.displayMetrics.widthPixels * 0.46f).toInt(),
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.END,
        )
        statusParams.topMargin = 40
        statusParams.rightMargin = 24
        if (intent.getBooleanExtra("clean", false)) status.visibility = android.view.View.GONE
        root.addView(status, statusParams)
        setContentView(root)
        surfaceView.holder.addCallback(this)
        wallpaperPath = intent.getStringExtra("wp")
        testRightClick = intent.getBooleanExtra("rc", false)
    }

    override fun surfaceCreated(holder: SurfaceHolder) = startProbe(holder)

    private fun startProbe(holder: SurfaceHolder) {
        if (displayId > 0) return
        scope.launch {
            setStatus("Shizuku 连接中…")
            val bind = runCatching { SpikeShell.connect(this@DexProbeActivity) }
                .getOrElse { "ERR ${it.message}" }
            if (!SpikeShell.isConnected()) {
                setStatus("Shizuku 连接失败: $bind")
                return@launch
            }
            setStatus("Shizuku 已连接，创建 ${probeWidth}×${probeHeight} @${probeDpi}dpi VirtualDisplay…\n$bind")
            var displaySurface = holder.surface
            if (intent.getBooleanExtra("comp", false)) {
                val comp = DexWallpaperCompositor.create(holder.surface, probeWidth, probeHeight)
                if (comp != null) {
                    val bitmap = wallpaperPath?.let { android.graphics.BitmapFactory.decodeFile(it) }
                        ?: DexWallpaperCompositor.loadWallpaper(this@DexProbeActivity)
                    if (bitmap != null) comp.setWallpaper(bitmap)
                    compositor = comp
                    displaySurface = comp.surface
                    Log.i("DexProbe", "compositor attached wallpaper=${bitmap != null}")
                } else {
                    Log.i("DexProbe", "compositor unavailable")
                }
            }
            val created = if (intent.getBooleanExtra("overlay", false)) {
                SpikeShell.createOverlayMirrorDisplay(
                    displaySurface, probeWidth, probeHeight, probeDpi, "dexcar-dex-probe-overlay",
                )
            } else {
                SpikeShell.createDisplay(
                    displaySurface,
                    probeWidth, probeHeight, probeDpi,
                    SpikeShell.DEX_PUBLIC_FLAG,
                    "dexcar-dex-probe",
                )
            }
            val id = Regex("id=(\\d+)").find(created)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            if (id <= 0) {
                setStatus("建屏失败:\n$created")
                return@launch
            }
            displayId = id
            setStatus("displayId=$id\n启动 Samsung DeX SecondaryLauncher…\n$created")
            val prepared = runCatching { DexDisplay.prepare(id) }
                .getOrElse { "ERR ${it.message}" }
            compositor?.let { comp ->
                DexCallOverlay.start(applicationContext, comp, probeWidth, probeHeight)
                probeCall(intent.getStringExtra("call"))
            }
            setStatus(
                "displayId=$id\n\n$prepared\n\n" +
                    "如果这里出现 DeX 桌面，就说明 VirtualDisplay→DeX 路径成立。"
            )
            Log.i("DexProbe", "created=$created prepared=$prepared")
            val bar = intent.getIntExtra("bar", 0)
            barHeightPx = intent.getIntExtra("barh", 56).takeIf { it > 0 } ?: 56
            if (bar > 0) {
                DexLockTaskbar.sync(applicationContext, id, true, barHeightPx)
                DexLockTaskbar.requestRefresh()
                Log.i("DexProbe", "lockTaskbar sync display=$id height=$barHeightPx")
            }
            if (intent.getBooleanExtra("watch", true)) {
                watchJob?.cancel()
                watchJob = scope.launch(Dispatchers.IO) {
                    while (isActive) {
                        runCatching { pollOnce() }
                            .onFailure { Log.w("DexProbe", "poll failed: ${it.message}") }
                        delay(500)
                    }
                }
            }
            val mcx = intent.getIntExtra("mcx", -1)
            val mcy = intent.getIntExtra("mcy", -1)
            if (mcx >= 0 && mcy >= 0) {
                val result = runCatching { SpikeShell.mouseClick(id, mcx, mcy) }
                    .getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }
                Log.i("DexProbe", "mouseClick display=$id at=$mcx,$mcy result=$result")
            }
            if (intent.getBooleanExtra("nk", false)) {
                val result = runCatching {
                    SpikeShell.consoleKey(id, android.view.KeyEvent.KEYCODE_APP_SWITCH, 0)
                }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }
                Log.i("DexProbe", "consoleKey APP_SWITCH display=$id result=$result")
            }
            if (testRightClick) {
                val result = runCatching { SpikeShell.secondaryClick(id, 620, 400) }
                    .getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }
                Log.i("DexProbe", "secondaryClick display=$id at=620,400 result=$result")
            }
        }
    }

    private suspend fun pollOnce() {
        val id = displayId
        if (id <= 0) return
        val snapshot = DexWindowControl.taskSnapshotFast(id)
        val task = snapshot?.top
        if (task == null) {
            if (compositor != null) {
                DexDisplayState.setDesktopVisible(true)
                DexWindowChrome.hide("probe_no_task")
                DexDisplayState.setFreeformWindows(emptyList())
                compositor?.requestRender()
            }
            return
        }
        if (lastTopTaskId != task.taskId) {
            lastTopTaskId = task.taskId
            DexDisplayState.bumpMaskTransition()
        }
        if (DexWindowControl.isLauncherHome(task)) {
            DexDisplayState.setDesktopVisible(true)
            DexWindowChrome.hide("probe_desktop")
            DexDisplayState.setFreeformWindows(emptyList())
        } else if (DexWindowControl.isRecentsTask(task)) {
            DexWindowChrome.hide("probe_recents")
            DexDisplayState.setDesktopVisible(false)
            DexDisplayState.setFreeformWindows(emptyList())
        } else if (task.mode == "freeform" && task.right > task.left && task.bottom > task.top) {
            DexDisplayState.setDesktopVisible(false)
            val bounds = runCatching {
                DexWindowChrome.syncTask(applicationContext, task, probeWidth, probeHeight, barHeightPx)
            }.getOrNull()
            val others = snapshot.visibleFreeforms
                .filter {
                    it.taskId != task.taskId && it.mode == "freeform" &&
                        it.right > it.left && it.bottom > it.top
                }
                .map { DexDisplayState.WindowBounds(it.left, it.top, it.right, it.bottom) }
            val masks = if (bounds != null && bounds.right > bounds.left && bounds.bottom > bounds.top) {
                (listOf(bounds) + others).distinct()
            } else {
                others
            }
            DexDisplayState.setFreeformWindows(masks)
        } else {
            DexDisplayState.setDesktopVisible(false)
            DexWindowChrome.hide("probe_not_freeform")
            DexDisplayState.setFreeformWindows(emptyList())
        }
        compositor?.requestRender()
    }

    private fun probeTap(x: Int, y: Int) {
        val down = CarTouchFrame.fromNative(MotionEvent.ACTION_DOWN, intArrayOf(0, x, y))
        val up = CarTouchFrame.fromNative(MotionEvent.ACTION_UP, intArrayOf(0, x, y))
        val callDown = down != null && DexCallOverlay.onTouch(down)
        val callUp = up != null && DexCallOverlay.onTouch(up)
        if (callDown || callUp) {
            Log.i("DexProbe", "callTap at=$x,$y consumed=$callDown/$callUp")
            return
        }
        val a = down != null && DexWindowChrome.onTouch(down)
        val b = up != null && DexWindowChrome.onTouch(up)
        Log.i("DexProbe", "chromeTap at=$x,$y consumed=$a/$b snap=${DexWindowChrome.snapshot()}")
    }

    private fun probeCall(name: String?) {
        val popup = name?.takeIf { it.isNotBlank() }?.let {
            CarCallPopup(null, io.github.q1029436821.dexcar.iap2.Iap2CallState.RINGING, it,
                controlsAvailable = true)
        }
        DexCallOverlay.showPreview(applicationContext, popup)
        Log.i("DexProbe", "probeCall name=$name")
    }

    private suspend fun probeDrag(x1: Int, y1: Int, x2: Int, y2: Int) {
        val down = CarTouchFrame.fromNative(MotionEvent.ACTION_DOWN, intArrayOf(0, x1, y1))
        val consumed = DexWindowChrome.onTouch(down ?: return)
        val steps = 10
        for (i in 1..steps) {
            val x = x1 + (x2 - x1) * i / steps
            val y = y1 + (y2 - y1) * i / steps
            val move = CarTouchFrame.fromNative(MotionEvent.ACTION_MOVE, intArrayOf(0, x, y)) ?: continue
            DexWindowChrome.onTouch(move)
            delay(24)
        }
        val up = CarTouchFrame.fromNative(MotionEvent.ACTION_UP, intArrayOf(0, x2, y2))
        if (up != null) DexWindowChrome.onTouch(up)
        Log.i("DexProbe", "chromeDrag from=$x1,$y1 to=$x2,$y2 consumed=$consumed snap=${DexWindowChrome.snapshot()}")
    }

    private fun toggleChromeMax() {
        val snap = DexWindowChrome.snapshot()
        if (snap == null) {
            Log.i("DexProbe", "toggleMax skipped: no chrome")
            return
        }
        val b = DexWindowChromeLayout.maxButtonBounds(snap.visual, snap.titleHeight)
        probeTap((b.left + b.right) / 2, (b.top + b.bottom) / 2)
    }

    private fun drawerTap(x: Int, y: Int) {
        val down = CarTouchFrame.fromNative(MotionEvent.ACTION_DOWN, intArrayOf(0, x, y))
        val up = CarTouchFrame.fromNative(MotionEvent.ACTION_UP, intArrayOf(0, x, y))
        if (down != null) DexLockAppDrawer.onFrame(down)
        if (up != null) DexLockAppDrawer.onFrame(up)
        Log.i("DexProbe", "drawerTap at=$x,$y")
    }

    private fun setStatus(text: String) {
        status.text = text
        Log.i("DexProbe", text)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}
    override fun surfaceDestroyed(holder: SurfaceHolder) {}

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        val id = displayId
        if (id > 0) handleControlIntent(id, intent)
    }

    /** 诊断用：已有副屏上按 Intent extra 执行鼠标点击 / 按键注入。 */
    private fun handleControlIntent(id: Int, cmd: Intent) {
        val mcx = cmd.getIntExtra("mcx", -1)
        val mcy = cmd.getIntExtra("mcy", -1)
        if (mcx >= 0 && mcy >= 0) {
            scope.launch(Dispatchers.IO) {
                val result = runCatching { SpikeShell.mouseClick(id, mcx, mcy) }
                    .getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }
                Log.i("DexProbe", "onNewIntent mouseClick display=$id at=$mcx,$mcy result=$result")
            }
        }
        val bar = cmd.getIntExtra("bar", -1)
        if (bar >= 0) {
            if (bar > 0) {
                DexLockTaskbar.sync(applicationContext, id, true, cmd.getIntExtra("barh", 56))
                DexLockTaskbar.requestRefresh()
            } else {
                DexLockTaskbar.hide()
            }
        }
        val key = cmd.getIntExtra("key", -1)
        if (key >= 0) {
            scope.launch(Dispatchers.IO) {
                val result = runCatching { SpikeShell.consoleKey(id, key, 0) }
                    .getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }
                Log.i("DexProbe", "onNewIntent consoleKey display=$id key=$key result=$result")
            }
        }
        if (cmd.getBooleanExtra("rc", false)) {
            val x = cmd.getIntExtra("rcx", 500)
            val y = cmd.getIntExtra("rcy", 300)
            scope.launch(Dispatchers.IO) {
                val result = runCatching { SpikeShell.secondaryClick(id, x, y) }
                    .getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }
                Log.i("DexProbe", "onNewIntent secondaryClick display=$id at=$x,$y result=$result")
            }
        }
        val mdrag = cmd.getStringExtra("mdrag")
        if (!mdrag.isNullOrBlank()) {
            val p = mdrag.split(',').map { it.trim().toIntOrNull() }
            if (p.size >= 4 && p[0] != null && p[1] != null && p[2] != null && p[3] != null) {
                val duration = p.getOrNull(4) ?: 800
                scope.launch(Dispatchers.IO) {
                    val result = runCatching {
                        SpikeShell.mouseDrag(id, p[0]!!, p[1]!!, p[2]!!, p[3]!!, duration)
                    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }
                    Log.i("DexProbe", "onNewIntent mouseDrag display=$id $mdrag result=$result")
                }
            }
        }
        // 锁屏应用抽屉 / 自绘标题栏测试钩子：通过 adb am start 发 Intent 触发。
        if (cmd.hasExtra("drawer")) {
            val open = cmd.getIntExtra("drawer", -1)
            if (open == 1) {
                if (!DexLockAppDrawer.isOpenFor(id)) {
                    DexLockAppDrawer.toggle(applicationContext, id, probeWidth, probeHeight, barHeightPx)
                    DexLockTaskbar.requestRefresh()
                }
            } else if (open == 0) {
                DexLockAppDrawer.closeForDisplay(id, "probe_cmd")
            }
        }
        if (cmd.hasExtra("call")) {
            probeCall(cmd.getStringExtra("call"))
        }
        if (cmd.getBooleanExtra("calloff", false)) {
            DexCallOverlay.showPreview(applicationContext, null)
        }
        val tap = cmd.getStringExtra("tap")
        if (!tap.isNullOrBlank()) {
            val p = tap.split(',').map { it.trim().toIntOrNull() }
            if (p.size == 2 && p[0] != null && p[1] != null) {
                scope.launch(Dispatchers.Main) { probeTap(p[0]!!, p[1]!!) }
            }
        }
        val drag = cmd.getStringExtra("drag")
        if (!drag.isNullOrBlank()) {
            val p = drag.split(',').map { it.trim().toIntOrNull() }
            if (p.size == 4 && p.all { it != null }) {
                scope.launch(Dispatchers.Main) { probeDrag(p[0]!!, p[1]!!, p[2]!!, p[3]!!) }
            }
        }
        if (cmd.getBooleanExtra("maxt", false)) {
            scope.launch(Dispatchers.Main) { toggleChromeMax() }
        }
        val dtap = cmd.getStringExtra("dtap")
        if (!dtap.isNullOrBlank()) {
            val p = dtap.split(',').map { it.trim().toIntOrNull() }
            if (p.size == 2 && p[0] != null && p[1] != null) {
                scope.launch(Dispatchers.Main) { drawerTap(p[0]!!, p[1]!!) }
            }
        }
    }

    override fun onDestroy() {
        watchJob?.cancel()
        watchJob = null
        scope.cancel()
        val id = displayId
        displayId = -1
        runCatching { DexWindowChrome.reset("probe_destroy") }
        runCatching { DexLockAppDrawer.closeAll("probe_destroy") }
        runCatching { DexLockTaskbar.hide() }
        runCatching { DexCallOverlay.stop() }
        val comp = compositor
        compositor = null
        // 释放显示是 binder + 系统窗口服务调用，可能阻塞数秒；放到 IO 并统一收尾，
        // 避免诊断页退出时在主线程触发 ANR。
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            if (id > 0) runCatching { SpikeShell.releaseDisplay(id) }
            runCatching { comp?.release() }
            runCatching { DexDisplay.restore() }
        }
        super.onDestroy()
    }
}
