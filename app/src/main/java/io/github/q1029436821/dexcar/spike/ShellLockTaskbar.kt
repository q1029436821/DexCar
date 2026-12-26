package io.github.q1029436821.dexcar.spike

import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.hardware.display.DisplayManager
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.os.Handler
import android.os.HandlerThread
import android.view.Gravity
import android.view.WindowManager
import io.github.q1029436821.dexcar.carui.DexLockTaskbarBarEntry
import io.github.q1029436821.dexcar.carui.DexLockTaskbarBarView
import io.github.q1029436821.dexcar.carui.DexLockTaskbarVisuals
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 在 shell 进程（Shizuku UserService，uid 2000）里显示锁屏补位任务栏。
 *
 * App 进程向 shell 创建的 VirtualDisplay 添加 Presentation 会被 Android 17 的 WMS 拒绝
 * （Unable to add window -- the specified display can not be found）；而窗口由建屏的
 * shell 进程添加时，display 归 shell 所有，窗口才能正常挂上去。视图绘制仍复用
 * [DexLockTaskbarBarView]，所有触摸由宿主 `taskbarTap` 分发，窗口设为 NOT_TOUCHABLE。
 */
internal class ShellLockTaskbar(
    private val appContext: Context,
    private val displayId: Int,
    private val heightPx: Int,
) {
    private val thread = HandlerThread("dexcar-lock-taskbar").apply { start() }
    private val handler = Handler(thread.looper)
    private var presentation: Presentation? = null
    private var barView: DexLockTaskbarBarView? = null
    private var pendingEntries: List<DexLockTaskbarBarEntry> = emptyList()
    private var pendingActive: String? = null
    @Volatile private var released = false
    @Volatile var shownDisplayId: Int = -1
        private set

    private fun <T> postSync(timeoutMs: Long, fallback: T, block: () -> T): T {
        if (released) return fallback
        val latch = CountDownLatch(1)
        var result = fallback
        val posted = handler.post {
            try {
                result = block()
            } catch (_: Throwable) {
            } finally {
                latch.countDown()
            }
        }
        if (!posted) return fallback
        return if (runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)) {
            result
        } else {
            fallback
        }
    }

    fun show(): String = postSync(2_500L, "ERR timeout") {
        runCatching {
            val dm = appContext.getSystemService(DisplayManager::class.java)
            val display = dm?.getDisplay(displayId)
            if (display == null || !display.isValid) {
                error("display=$displayId unavailable")
            }
            presentation?.let { runCatching { it.dismiss() } }
            val presentation = object : Presentation(appContext, display) {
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
                    w.setLayout(WindowManager.LayoutParams.MATCH_PARENT, heightPx)
                    // shell 进程 uid=2000，窗口 packageName 必须是 com.android.shell，
                    // 否则 WMS 报 "Given calling package ... does not match caller's uid 2000"。
                    w.attributes = w.attributes.apply { packageName = "com.android.shell" }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        w.attributes = w.attributes.apply {
                            layoutInDisplayCutoutMode =
                                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                        }
                    }
                    val view = DexLockTaskbarBarView(context, heightPx)
                    barView = view
                    setContentView(view)
                    view.submit(pendingEntries, pendingActive)
                }
            }
            presentation.show()
            this@ShellLockTaskbar.presentation = presentation
            shownDisplayId = displayId
            "OK display=$displayId height=$heightPx"
        }.getOrElse {
            Log.w("DexCar-Shell", "shell lock taskbar show failed", it)
            "ERR ${it.javaClass.simpleName}: ${it.message.orEmpty().take(160)}"
        }
    }

    fun update(packages: Array<String>, labels: Array<String>, activePackage: String?) {
        if (released) return
        val entries = packages.mapIndexed { index, pkg ->
            DexLockTaskbarVisuals.entryOf(appContext, pkg, labels.getOrNull(index))
        }
        pendingEntries = entries
        pendingActive = activePackage
        handler.post {
            if (!released) barView?.submit(entries, activePackage)
        }
    }

    fun flash(x: Int) {
        if (released) return
        handler.post { if (!released) barView?.flash(x) }
    }

    fun dismiss(waitMs: Long = 1_200L) {
        if (released) return
        released = true
        val latch = CountDownLatch(1)
        val posted = handler.post {
            runCatching { presentation?.dismiss() }
            presentation = null
            barView = null
            shownDisplayId = -1
            latch.countDown()
            runCatching { thread.quitSafely() }
        }
        if (posted) runCatching { latch.await(waitMs, TimeUnit.MILLISECONDS) }
        if (!posted) runCatching { thread.quitSafely() }
    }
}