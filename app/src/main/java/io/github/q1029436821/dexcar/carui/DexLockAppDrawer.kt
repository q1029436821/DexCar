package io.github.q1029436821.dexcar.carui

import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import io.github.q1029436821.dexcar.session.DexCarRepo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.Collator
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs

/** 锁屏应用抽屉里的一个可启动应用。 */
internal data class DexDrawerApp(
    val packageName: String,
    val component: String,
    val label: String,
)

/**
 * 锁屏补位任务栏右侧“所有应用”按钮对应的应用抽屉。
 *
 * 与补位任务栏一样不建任何 Window：打开时把应用网格画成位图，交给
 * [DexWallpaperCompositor.setOverlayBitmap] 贴在任务栏上方的内容区；触摸由宿主
 * [CarUiCaster] 转入 [onFrame] 处理（点击图标启动、左右滑动/箭头翻页、关闭按钮收起）。
 * 启动应用不强制全屏，跟随副屏 mode 5 以带三星 DeX 标题栏的自由窗口打开。
 */
internal object DexLockAppDrawer {
    private const val CACHE_TTL_MS = 60_000L
    private const val SWIPE_THRESHOLD_PX = 70
    private const val SWIPE_SLOPE = 1.4f

    private val main = Handler(Looper.getMainLooper())
    private val io = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val cachedApps = AtomicReference<List<DexDrawerApp>?>(null)
    @Volatile private var cachedAt = 0L

    @Volatile private var openDisplayId = -1
    private var openContext: Context? = null
    private var metrics: DexLockAppDrawerLayout.Metrics? = null
    private var apps: List<DexDrawerApp> = emptyList()
    private var currentPage = 0
    private var loading = false
    private var loadJob: Job? = null
    private var iconWarmJob: Job? = null
    private var iconWarmToken = 0
    private var warmPage = -1
    private var warmDisplay = -1

    private var tracking = false
    private var downX = 0
    private var downY = 0
    /** 抽屉关闭后的短暂触摸门禁：吞掉误触，避免关闭手势/关闭按钮的下一帧透传到桌面启动应用。 */
    @Volatile private var touchGuardUntil = 0L

    fun isOpenFor(displayId: Int): Boolean = displayId > 0 && openDisplayId == displayId

    fun shouldSwallowTouch(): Boolean = SystemClock.uptimeMillis() < touchGuardUntil

    /** 任务栏“所有应用”按钮：开则关、关则开。 */
    fun toggle(app: Context, displayId: Int, screenW: Int, screenH: Int, barHeightPx: Int) {
        val ctx = app.applicationContext ?: app
        main.post {
            if (openDisplayId == displayId) {
                closeOnMain(displayId, "apps_button")
            } else {
                openOnMain(ctx, displayId, screenW, screenH, barHeightPx)
            }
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
        if (openDisplayId <= 0) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            closeOnMain(openDisplayId, reason)
        } else {
            main.post {
                val target = openDisplayId
                if (target > 0) closeOnMain(target, reason)
            }
        }
    }

    fun cancelGesture() {
        tracking = false
    }

    /** 主线程调用：处理抽屉内容区的触摸（任务栏底部仍走原有任务栏点击逻辑）。 */
    fun onFrame(frame: CarTouchFrame) {
        if (openDisplayId <= 0) return
        when (frame.masked) {
            android.view.MotionEvent.ACTION_DOWN -> {
                tracking = frame.pointerCount == 1
                downX = frame.x
                downY = frame.y
            }
            android.view.MotionEvent.ACTION_MOVE -> Unit
            android.view.MotionEvent.ACTION_UP -> {
                if (!tracking) return
                tracking = false
                val dx = frame.x - downX
                val dy = frame.y - downY
                if (abs(dx) >= SWIPE_THRESHOLD_PX && abs(dx) > abs(dy) * SWIPE_SLOPE) {
                    turnPage(if (dx < 0) 1 else -1)
                } else {
                    handleTap(frame.x, frame.y)
                }
            }
            android.view.MotionEvent.ACTION_CANCEL -> tracking = false
            else -> if (frame.masked == android.view.MotionEvent.ACTION_POINTER_DOWN) tracking = false
        }
    }

    private fun openOnMain(ctx: Context, displayId: Int, screenW: Int, screenH: Int, barHeightPx: Int) {
        val comp = DexWallpaperCompositor.active
        if (comp == null || displayId <= 0 || screenW <= 0 || screenH <= barHeightPx || barHeightPx <= 0) {
            DexCarRepo.log(
                "DEX: app_drawer open skipped display=$displayId compositor=${comp != null} " +
                    "screen=${screenW}x$screenH bar=$barHeightPx",
            )
            return
        }
        val contentH = screenH - barHeightPx
        CarRecentsOverlay.closeForDisplay(displayId, "app_drawer_open")
        val m = DexLockAppDrawerLayout.metrics(screenW, contentH)
        openContext = ctx
        openDisplayId = displayId
        metrics = m
        currentPage = 0
        tracking = false
        touchGuardUntil = 0L
        iconWarmToken++
        warmPage = -1
        warmDisplay = -1
        iconWarmJob?.cancel()
        iconWarmJob = null
        val cached = cachedApps.get()
        val fresh = cached != null && SystemClock.elapsedRealtime() - cachedAt < CACHE_TTL_MS
        if (fresh) {
            apps = cached.orEmpty()
            loading = false
        } else {
            apps = emptyList()
            loading = true
        }
        DexLockTaskbar.notifyDrawerChanged(displayId)
        renderAndUpload()
        DexCarRepo.log(
            "DEX: app_drawer open display=$displayId content=${m.width}x${m.height} " +
                "cols=${m.columns} rows=${m.rows} pageSize=${m.pageSize} cached=${cached?.size ?: -1}",
        )
        if (!fresh) loadAppsAsync(ctx, displayId)
    }

    private fun closeOnMain(displayId: Int, reason: String) {
        if (openDisplayId <= 0 && metrics == null) return
        val closing = openDisplayId
        openDisplayId = -1
        openContext = null
        metrics = null
        apps = emptyList()
        loading = false
        currentPage = 0
        tracking = false
        touchGuardUntil = SystemClock.uptimeMillis() + 320L
        loadJob?.cancel()
        loadJob = null
        iconWarmToken++
        iconWarmJob?.cancel()
        iconWarmJob = null
        warmPage = -1
        warmDisplay = -1
        runCatching { DexWallpaperCompositor.active?.setOverlayBitmap(null, 0) }
        if (closing > 0) DexLockTaskbar.notifyDrawerChanged(closing)
        DexCarRepo.log(
            "DEX: app_drawer close display=${if (displayId > 0) displayId else closing} " +
                "reason=$reason touchGuardMs=320",
        )
    }

    private fun loadAppsAsync(ctx: Context, displayId: Int) {
        loadJob?.cancel()
        loadJob = io.launch {
            val list = runCatching { loadLaunchableApps(ctx) }
                .onFailure { DexCarRepo.log("DEX: app_drawer load failed ${it.javaClass.simpleName}: ${it.message}") }
                .getOrDefault(emptyList())
            main.post {
                if (openDisplayId != displayId) return@post
                apps = list
                loading = false
                if (list.isNotEmpty()) {
                    cachedApps.set(list)
                    cachedAt = SystemClock.elapsedRealtime()
                } else {
                    cachedAt = 0L
                }
                val m = metrics
                if (m != null) {
                    currentPage = DexLockAppDrawerLayout.clampPage(
                        currentPage, DexLockAppDrawerLayout.pageCount(list.size, m.pageSize),
                    )
                }
                renderAndUpload()
                DexCarRepo.log("DEX: app_drawer loaded display=$displayId count=${list.size}")
            }
        }
    }

    private fun loadLaunchableApps(ctx: Context): List<DexDrawerApp> {
        val pm = ctx.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val excluded = setOf(
            ctx.packageName,
            DexWindowControl.LAUNCHER_PACKAGE,
            "com.android.systemui",
            "com.samsung.android.honeyboard",
            "com.sec.android.inputmethod",
        )
        val seen = HashSet<String>()
        val result = ArrayList<DexDrawerApp>()
        val resolved = pm.queryIntentActivities(intent, 0)
        for (info in resolved) {
            val activity = info.activityInfo ?: continue
            val pkg = activity.packageName ?: continue
            if (pkg in excluded || !seen.add(pkg)) continue
            val label = runCatching { info.loadLabel(pm)?.toString()?.trim() }
                .getOrNull()
                ?.takeIf { it.isNotEmpty() }
                ?: pkg.substringAfterLast('.')
            val component = "$pkg/${activity.name}"
            result += DexDrawerApp(pkg, component, label)
        }
        val collator = runCatching { Collator.getInstance(Locale.CHINA) }.getOrNull()
        if (collator != null) {
            result.sortWith { a, b -> collator.compare(a.label, b.label) }
        } else {
            result.sortWith(compareBy { it.label.lowercase(Locale.ROOT) })
        }
        return result
    }

    private fun turnPage(delta: Int) {
        val m = metrics ?: return
        val pageCount = DexLockAppDrawerLayout.pageCount(apps.size, m.pageSize)
        val next = DexLockAppDrawerLayout.clampPage(currentPage + delta, pageCount)
        if (next == currentPage) return
        currentPage = next
        iconWarmToken++
        warmPage = -1
        warmDisplay = -1
        iconWarmJob?.cancel()
        iconWarmJob = null
        renderAndUpload()
    }

    private fun handleTap(x: Int, y: Int) {
        val m = metrics ?: return
        val pageCount = DexLockAppDrawerLayout.pageCount(apps.size, m.pageSize)
        val countOnPage = DexLockAppDrawerLayout.pageItemsCount(currentPage, m.pageSize, apps.size)
        when (val hit = DexLockAppDrawerLayout.hit(m, pageCount, countOnPage, x, y)) {
            DexLockAppDrawerLayout.Hit.Close -> closeOnMain(openDisplayId, "close_button")
            DexLockAppDrawerLayout.Hit.Prev -> turnPage(-1)
            DexLockAppDrawerLayout.Hit.Next -> turnPage(1)
            is DexLockAppDrawerLayout.Hit.App -> {
                val index = DexLockAppDrawerLayout.pageItemsStart(currentPage, m.pageSize, apps.size) + hit.index
                val app = apps.getOrNull(index) ?: return
                launchApp(openDisplayId, app)
            }
            DexLockAppDrawerLayout.Hit.None -> Unit
        }
    }

    private fun launchApp(displayId: Int, app: DexDrawerApp) {
        closeOnMain(displayId, "launch ${app.packageName}")
        DexCarRepo.log("DEX: app_drawer launch display=$displayId pkg=${app.packageName} comp=${app.component}")
        io.launch {
            val result = try {
                DexWindowControl.launchComponentOnDisplay(displayId, app.component)
            } catch (ce: kotlinx.coroutines.CancellationException) {
                throw ce
            } catch (t: Throwable) {
                "ERR ${t.javaClass.simpleName}: ${t.message}"
            }
            DexCarRepo.log("DEX: app_drawer launch result pkg=${app.packageName} $result")
            if (result.startsWith("exit=0")) {
                delay(320)
                DexLockTaskbar.requestRefresh()
            }
        }
    }

    private fun renderAndUpload() {
        val m = metrics ?: return
        val ctx = openContext ?: return
        if (openDisplayId <= 0) return
        val comp = DexWallpaperCompositor.active
        if (comp == null) {
            DexCarRepo.log("DEX: app_drawer render skipped compositor=null")
            return
        }
        val bitmap = runCatching {
            DexLockAppDrawerRenderer.render(m, apps, currentPage, loading) { pkg ->
                DexLockTaskbarVisuals.peek(pkg)?.icon
            }
        }.getOrElse {
            DexCarRepo.log("DEX: app_drawer render failed ${it.javaClass.simpleName}: ${it.message}")
            null
        } ?: return
        comp.setOverlayBitmap(bitmap, m.height)
        warmVisibleIcons(ctx, m)
    }

    private fun warmVisibleIcons(ctx: Context, m: DexLockAppDrawerLayout.Metrics) {
        if (loading || apps.isEmpty()) return
        val display = openDisplayId
        val page = currentPage
        val start = DexLockAppDrawerLayout.pageItemsStart(page, m.pageSize, apps.size)
        val count = DexLockAppDrawerLayout.pageItemsCount(page, m.pageSize, apps.size)
        val missing = (start until start + count)
            .mapNotNull { apps.getOrNull(it) }
            .filter { DexLockTaskbarVisuals.peek(it.packageName) == null }
        if (missing.isEmpty()) return
        if (warmDisplay == display && warmPage == page) return
        warmDisplay = display
        warmPage = page
        val token = ++iconWarmToken
        iconWarmJob?.cancel()
        iconWarmJob = io.launch {
            for (app in missing) {
                if (openDisplayId != display || currentPage != page || token != iconWarmToken) return@launch
                runCatching { DexLockTaskbarVisuals.get(ctx, app.packageName, app.label) }
            }
            main.post {
                if (token == iconWarmToken && openDisplayId == display && currentPage == page) {
                    warmDisplay = -1
                    warmPage = -1
                    renderAndUpload()
                }
            }
        }
    }
}