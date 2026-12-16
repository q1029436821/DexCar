package io.github.q1029436821.dexcar.dexprobe

import android.app.Activity
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.PixelFormat
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.WindowManager
import android.util.Log
import android.view.Gravity
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import io.github.q1029436821.dexcar.carui.DexDisplay
import io.github.q1029436821.dexcar.carui.DexOverlayWindow
import io.github.q1029436821.dexcar.spike.SpikeShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * ImageReader 捕获验证页：把 VirtualDisplay 的输出 Surface 换成 ImageReader，
 * 只验证 DeX 是否真的在往这块 Surface 出帧，不接编码器、不推流。
 */
class DexCaptureProbeActivity : Activity() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val frames = AtomicInteger(0)
    private val firstFrameSaved = AtomicBoolean(false)
    private val saveExecutor = Executors.newSingleThreadExecutor()
    @Volatile private var lastWidth = 0
    @Volatile private var lastHeight = 0
    @Volatile private var lastFormat = 0
    @Volatile private var firstFrameAt = 0L
    @Volatile private var lastFrameAt = 0L
    private var reader: ImageReader? = null
    private var captureThread: HandlerThread? = null
    private var displayId = -1
    private var overlay: DexOverlayWindow? = null
    private lateinit var status: TextView
    private lateinit var stats: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val root = FrameLayout(this)
        root.setBackgroundColor(Color.BLACK)

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(28, 28, 28, 28)
            setBackgroundColor(0xCC000000.toInt())
        }
        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            text = "DeX 画面捕获测试\n正在准备…"
        }
        stats = TextView(this).apply {
            setTextColor(0xFF66E0FF.toInt())
            textSize = 15f
            setPadding(0, 20, 0, 20)
            text = "帧数 0 · 等待首帧"
        }
        val exit = Button(this).apply {
            text = "释放并退出"
            setOnClickListener { finish() }
        }
        panel.addView(status)
        panel.addView(stats)
        panel.addView(exit)
        root.addView(panel, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
        setContentView(root)
        startProbe()
        mainHandler.post(ticker)
    }

    private fun startProbe() {
        scope.launch {
            setStatus("连接 Shizuku…")
            val bind = runCatching { SpikeShell.connect(this@DexCaptureProbeActivity) }
                .getOrElse { "ERR ${it.message}" }
            if (!SpikeShell.isConnected()) {
                setStatus("Shizuku 连接失败：$bind")
                return@launch
            }
            val thread = HandlerThread("dex-capture").also { it.start() }
            captureThread = thread
            val ir = ImageReader.newInstance(WIDTH, HEIGHT, PixelFormat.RGBA_8888, 3)
            reader = ir
            ir.setOnImageAvailableListener({ r ->
                val image = r.acquireLatestImage() ?: return@setOnImageAvailableListener
                try {
                    val n = frames.incrementAndGet()
                    lastWidth = image.width
                    lastHeight = image.height
                    lastFormat = image.format
                    val now = System.currentTimeMillis()
                    if (firstFrameAt == 0L) firstFrameAt = now
                    lastFrameAt = now
                    if (n <= 3 || n % 60 == 0) {
                        Log.i(TAG, "frame=$n ${image.width}x${image.height} format=${image.format} ts=${image.timestamp}")
                    }
                    // 每 60 帧覆盖保存一张，确保拿到的是 DeX 启动后的画面，而不是首帧白屏。
                    if (n % 60 == 0) {
                        val bmp = Bitmap.createBitmap(image.width, image.height, Bitmap.Config.ARGB_8888)
                        image.planes[0].buffer.rewind()
                        bmp.copyPixelsFromBuffer(image.planes[0].buffer)
                        saveExecutor.execute {
                            val out = File(getExternalFilesDir(null), "dex-live-frame.png")
                            runCatching {
                                FileOutputStream(out).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                                Log.i(TAG, "live frame saved n=$n ${out.absolutePath} bytes=${out.length()}")
                            }.onFailure { Log.w(TAG, "save live frame failed", it) }
                            bmp.recycle()
                        }
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "frame read failed", t)
                } finally {
                    image.close()
                }
            }, Handler(thread.looper))

            setStatus("VirtualDisplay 建屏中（ImageReader ${WIDTH}x$HEIGHT RGBA_8888）…\n$bind")
            val created = withContext(Dispatchers.IO) {
                SpikeShell.createDisplay(
                    ir.surface, WIDTH, HEIGHT, DPI,
                    SpikeShell.DEX_PUBLIC_FLAG,
                    "dexcar-dex-capture",
                )
            }
            val id = Regex("id=(\\d+)").find(created)?.groupValues?.get(1)?.toIntOrNull() ?: -1
            if (id <= 0) {
                setStatus("建屏失败：\n$created")
                return@launch
            }
            displayId = id
            setStatus("displayId=$id\n启动 DeX SecondaryLauncher…\n$created")
            val prepared = withContext(Dispatchers.IO) { DexDisplay.prepare(id) }
            // 仅用于实机验证：把真实悬浮控制条画到这块虚显上，捕获帧里应能看到它。
            runCatching {
                overlay = DexOverlayWindow(this@DexCaptureProbeActivity, id).also { it.show() }
                Log.i(TAG, "overlay shown display=$id")
            }.onFailure { Log.w(TAG, "overlay show failed", it) }
            setStatus(
                "displayId=$id · 等待 DeX 出帧\n$prepared\n\n" +
                    "如果帧数持续增长，说明 ImageReader 捕获链路打通。"
            )
            Log.i(TAG, "created=$created prepared=$prepared")
        }
    }

    private val ticker = object : Runnable {
        override fun run() {
            val n = frames.get()
            val age = if (lastFrameAt == 0L) 0 else (System.currentTimeMillis() - lastFrameAt) / 1000
            val fps = if (firstFrameAt == 0L || lastFrameAt <= firstFrameAt) 0.0
                else (n - 1) * 1000.0 / (lastFrameAt - firstFrameAt)
            stats.text = if (n == 0) {
                "帧数 0 · ${if (displayId > 0) "已建屏，等待首帧…" else "等待建屏…"}"
            } else {
                "帧数 $n · ${lastWidth}x$lastHeight · fmt=$lastFormat\n" +
                    "平均 ${"%.1f".format(fps)} fps · 最近一帧 ${age}s 前"
            }
            mainHandler.postDelayed(this, 500)
        }
    }

    private fun setStatus(text: String) {
        status.text = "DeX 画面捕获测试\n$text"
        Log.i(TAG, text)
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(ticker)
        runCatching { overlay?.dismiss() }
        overlay = null
        scope.cancel()
        if (displayId > 0) {
            runCatching { SpikeShell.releaseDisplay(displayId) }
            displayId = -1
        }
        runCatching { reader?.close() }
        reader = null
        captureThread?.quitSafely()
        captureThread = null
        saveExecutor.shutdown()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch { DexDisplay.restore() }
        super.onDestroy()
    }

    companion object {
        private const val TAG = "DexCapture"
        private const val WIDTH = 1920
        private const val HEIGHT = 1080
        private const val DPI = 280
    }
}
