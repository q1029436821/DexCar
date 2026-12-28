package io.github.q1029436821.dexcar.carui

import android.content.Context
import android.os.SystemClock
import android.view.MotionEvent
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 自由窗口自绘标题栏控制器。
 *
 * One UI 9 的 DeX 虚拟屏不绘制系统标题栏，所以 DexCar 把应用任务顶部让出
 * [DexWindowChromeLayout.titleHeight] 像素，自己画「拖动把手 + 应用名 + 全屏/窗口 + 最小化 +
 * 关闭」按钮，并把标题栏区域的触摸截下来：拖动时实时改合成器里的标题栏位置，同时通过 Shizuku
 * `am task resize` 把真实任务跟过去；点按钮切换铺满/还原、最小化到任务栏、关闭任务。
 *
 * 每个应用的常规窗口宽度受 [DexWindowProfilePolicy] 约束（微信默认竖向窗口、限制常规最大宽度，
 * 网易云/抖音限制最小宽度），并把最后一次正常尺寸保存在 [DexWindowProfiles]。
 *
 * 状态由 watch 线程（syncTask）、触摸线程（onTouch）和 resize 工作线程共同访问，
 * 统一用 [lock] 保护；真正耗时的 shell 调用放在锁外/异步合并通道里，不阻塞触摸。
 */
internal object DexWindowChrome {
    private enum class Gesture { NONE, DRAG, RESIZE, BUTTON }

    data class Snapshot(
        val taskId: Int,
        val visual: DexDisplayState.WindowBounds,
        val content: DexDisplayState.WindowBounds,
        val titleHeight: Int,
        val maximized: Boolean,
        val label: String,
        val screenW: Int,
        val screenH: Int,
        val barPx: Int,
    )

    private class WindowState(
        val taskId: Int,
        var packageName: String,
        var label: String,
        var visual: DexDisplayState.WindowBounds,
        var content: DexDisplayState.WindowBounds,
        var expectedContent: DexDisplayState.WindowBounds,
        var maximized: Boolean,
        var restoreVisual: DexDisplayState.WindowBounds?,
        val titleHeight: Int,
        var screenW: Int,
        var screenH: Int,
        var barPx: Int,
        var minWidth: Int,
        var maxNormalWidth: Int,
        var updatedAt: Long,
        var failed: Boolean = false,
    )

    private data class ResizeRequest(
        val taskId: Int,
        val bounds: DexDisplayState.WindowBounds,
        val reason: String,
    )

    private val lock = Any()
    private val states = object : LinkedHashMap<Int, WindowState>(16, 0.75f, true) {}
    private val labels = ConcurrentHashMap<String, String>()

    @Volatile
    private var visible: Snapshot? = null

    // 以下渲染缓存只在 lock 内读写，用来判断是否需要重新上传标题栏位图。
    private var renderedTaskId = -1
    private var renderedWidth = -1
    private var renderedMax = false
    private var renderedLabel = ""

    private var gesture = Gesture.NONE
    private var gestureTaskId = -1
    private var gestureDownX = 0
    private var gestureDownY = 0
    private var gestureStartVisual: DexDisplayState.WindowBounds? = null
    private var gestureResizeEdge = DexWindowChromeLayout.Hit.NONE
    private var gestureButtonHit = DexWindowChromeLayout.Hit.NONE
    private var gestureMoved = false

    private val closingTasks: MutableSet<Int> = ConcurrentHashMap.newKeySet()
    private val minimizingTasks: MutableSet<Int> = ConcurrentHashMap.newKeySet()

    private val resizeChannel = Channel<ResizeRequest>(Channel.CONFLATED)
    private val workerStarted = AtomicBoolean(false)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /** 最近一次显示的标题栏快照（无窗口时为 null）。 */
    fun snapshot(): Snapshot? = visible

    fun isDecorated(taskId: Int): Boolean = synchronized(lock) {
        val st = states[taskId]
        st != null && !st.failed
    }

    fun visibleContentBounds(): DexDisplayState.WindowBounds? = visible?.content

    private fun labelFor(context: Context, packageName: String): String =
        labels.getOrPut(packageName) {
            runCatching {
                val pm = context.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString()
            }.getOrNull()?.takeIf { it.isNotBlank() }
                ?: packageName.substringAfterLast('.', packageName)
        }

    /**
     * watch 轮询到副屏最上层是自由窗口任务时调用。
     * 返回应用内容区域（用于壁纸合成器保护窗口内部不被抠透明）；非自由窗口返回 null。
     */
    suspend fun syncTask(
        context: Context,
        task: DexWindowControl.DeckTask,
        screenW: Int,
        screenH: Int,
        barPx: Int,
    ): DexDisplayState.WindowBounds? {
        if (task.mode != "freeform" || task.right <= task.left || task.bottom <= task.top ||
            task.packageName.isBlank() || screenW < 160 || screenH < 160
        ) {
            hide("not_freeform")
            return null
        }
        if (DexWallpaperCompositor.active == null) {
            hide("no_compositor")
            return DexDisplayState.WindowBounds(task.left, task.top, task.right, task.bottom)
        }
        val taskBounds = DexDisplayState.WindowBounds(task.left, task.top, task.right, task.bottom)
        if (closingTasks.contains(task.taskId)) {
            // 关闭命令执行中：保持现状态，别在任务被系统移除前又重建一次标题栏。
            val existing = synchronized(lock) { states[task.taskId]?.content }
            return existing ?: taskBounds
        }
        val titleH = DexWindowChromeLayout.titleHeight(screenH)
        val label = labelFor(context, task.packageName)
        var created: WindowState? = null
        var resizeNeeded: ResizeRequest? = null
        var adoptResize: ResizeRequest? = null
        var effective: DexDisplayState.WindowBounds = taskBounds

        synchronized(lock) {
            val now = SystemClock.uptimeMillis()
            var st = states[task.taskId]
            if (st == null) {
                val minW = DexWindowProfilePolicy.minWidthPx(task.packageName, screenW)
                val maxW = DexWindowProfilePolicy.maxNormalWidthPx(task.packageName, screenW)
                val saved = DexWindowProfiles.savedVisual(task.packageName, screenW, screenH)
                val visual = DexWindowProfilePolicy.targetVisual(
                    task.packageName, taskBounds, screenW, screenH, barPx, titleH, saved,
                )
                val content = DexWindowChromeLayout.contentFromVisual(visual, titleH)
                st = WindowState(
                    taskId = task.taskId,
                    packageName = task.packageName,
                    label = label,
                    visual = visual,
                    content = content,
                    expectedContent = content,
                    maximized = false,
                    restoreVisual = visual,
                    titleHeight = titleH,
                    screenW = screenW,
                    screenH = screenH,
                    barPx = barPx,
                    minWidth = minW,
                    maxNormalWidth = maxW,
                    updatedAt = now,
                )
                states[task.taskId] = st
                trimStatesLocked(task.taskId)
                created = st
                if (!DexWindowChromeLayout.sameBounds(taskBounds, content, 0)) {
                    resizeNeeded = ResizeRequest(task.taskId, content, "decorate")
                }
                effective = content
            } else if (st.failed) {
                hideLocked("decoration_failed")
                return taskBounds
            } else {
                st.label = label
                st.screenW = screenW
                st.screenH = screenH
                st.barPx = barPx
                st.minWidth = DexWindowProfilePolicy.minWidthPx(st.packageName, screenW)
                st.maxNormalWidth = DexWindowProfilePolicy.maxNormalWidthPx(st.packageName, screenW)
                val expected = st.expectedContent
                when {
                    DexWindowChromeLayout.sameBounds(taskBounds, expected) -> {
                        st.content = taskBounds
                        st.expectedContent = taskBounds
                    }
                    DexWindowChromeLayout.sameBounds(taskBounds, st.content) -> {
                        // 系统还没刷新出来 / 拖动过程中的旧 poll，保持本地实时位置。
                    }
                    now - st.updatedAt > 1_400L && !isGestureForLocked(st.taskId) -> {
                        // 外部改了任务边界（例如系统强制重排）：以任务实际边界为准重新对齐标题栏。
                        val isFull = taskBounds.left <= 2 && taskBounds.right >= screenW - 2 &&
                            taskBounds.bottom >= screenH - barPx - 2
                        val visual = DexWindowChromeLayout.clampVisual(
                            DexDisplayState.WindowBounds(
                                taskBounds.left,
                                (taskBounds.top - titleH).coerceAtLeast(0),
                                taskBounds.right,
                                taskBounds.bottom,
                            ),
                            screenW, screenH, barPx, titleH,
                            st.minWidth, if (isFull) screenW else st.maxNormalWidth,
                        )
                        st.visual = visual
                        st.content = DexWindowChromeLayout.contentFromVisual(visual, titleH)
                        st.expectedContent = st.content
                        st.maximized = isFull
                        st.updatedAt = now
                        if (!DexWindowChromeLayout.sameBounds(st.content, taskBounds, 0)) {
                            adoptResize = ResizeRequest(st.taskId, st.content, "adopt_clamp")
                        }
                        DexCarRepo.log("DEX: window_chrome adopt task=${st.taskId} bounds=$taskBounds visual=$visual")
                    }
                    else -> {
                        // 等异步 resize 生效，先不把本地状态改回旧值。
                    }
                }
                publishLocked(st, forceBitmap = false)
                effective = st.content
            }
        }

        if (created != null) {
            val req = resizeNeeded
            var ok = true
            var detail = "no_resize"
            if (req != null) {
                val result = runCatching { ShizukuTools.exec(resizeCommand(req), 3_000) }.getOrNull()
                ok = result != null && result.code == 0
                detail = "exit=${result?.code} err=${result?.err?.trim()?.take(80)}"
            }
            val st = created
            synchronized(lock) {
                if (!ok) {
                    st.failed = true
                    if (visible?.taskId == st.taskId) {
                        visible = null
                        DexWallpaperCompositor.active?.clearChrome()
                        resetRenderCacheLocked()
                    }
                    DexCarRepo.log("DEX: window_chrome decorate_failed task=${st.taskId} bounds=${st.content} $detail")
                } else {
                    publishLocked(st, forceBitmap = true)
                    DexCarRepo.log(
                        "DEX: window_chrome decorate task=${st.taskId} pkg=${st.packageName} label=${st.label} " +
                            "visual=${st.visual} content=${st.content} $detail",
                    )
                }
            }
            return if (ok) st.content else taskBounds
        }
        if (adoptResize != null) enqueueResizeLocked(adoptResize!!)
        return effective
    }

    /** 顶层不再是自由窗口（回桌面/全屏/切源）时调用，只撤掉标题栏，不丢任务的还原边界。 */
    fun hide(reason: String) {
        synchronized(lock) { hideLocked(reason) }
    }

    private fun hideLocked(reason: String) {
        val old = visible
        gesture = Gesture.NONE
        gestureStartVisual = null
        gestureResizeEdge = DexWindowChromeLayout.Hit.NONE
        gestureButtonHit = DexWindowChromeLayout.Hit.NONE
        gestureMoved = false
        if (old == null) return
        visible = null
        resetRenderCacheLocked()
        DexWallpaperCompositor.active?.clearChrome()
        DexCarRepo.log("DEX: window_chrome hide task=${old.taskId} reason=$reason")
    }

    /** 会话停止/测试页退出：清空全部窗口状态与正在进行的拖动。 */
    fun reset(reason: String) {
        synchronized(lock) {
            val had = visible
            visible = null
            gesture = Gesture.NONE
            gestureStartVisual = null
            gestureResizeEdge = DexWindowChromeLayout.Hit.NONE
            gestureButtonHit = DexWindowChromeLayout.Hit.NONE
            gestureMoved = false
            closingTasks.clear()
            minimizingTasks.clear()
            states.clear()
            resetRenderCacheLocked()
            if (had != null) DexWallpaperCompositor.active?.clearChrome()
        }
        if (reason.isNotBlank()) DexCarRepo.log("DEX: window_chrome reset reason=$reason")
    }

    private fun resetRenderCacheLocked() {
        renderedTaskId = -1
        renderedWidth = -1
        renderedMax = false
        renderedLabel = ""
    }

    private fun isGestureForLocked(taskId: Int): Boolean =
        gesture != Gesture.NONE && gestureTaskId == taskId

    private fun trimStatesLocked(keep: Int) {
        if (states.size <= 24) return
        val iter = states.entries.iterator()
        while (states.size > 24 && iter.hasNext()) {
            val e = iter.next()
            if (e.key != keep) iter.remove()
        }
    }

    private fun snapshotOf(st: WindowState): Snapshot = Snapshot(
        taskId = st.taskId,
        visual = st.visual,
        content = st.content,
        titleHeight = st.titleHeight,
        maximized = st.maximized,
        label = st.label,
        screenW = st.screenW,
        screenH = st.screenH,
        barPx = st.barPx,
    )

    private fun publishLocked(st: WindowState, forceBitmap: Boolean) {
        val next = snapshotOf(st)
        val old = visible
        val changed = old != next
        if (!changed && !forceBitmap) return
        visible = next
        val comp = DexWallpaperCompositor.active ?: return
        val needBitmap = forceBitmap ||
            renderedTaskId != st.taskId ||
            renderedWidth != DexWindowChromeLayout.width(st.visual) ||
            renderedMax != st.maximized ||
            renderedLabel != st.label
        if (needBitmap) {
            val bmp = DexWindowChromeRenderer.render(
                widthPx = DexWindowChromeLayout.width(st.visual),
                titleHeight = st.titleHeight,
                label = st.label,
                maximized = st.maximized,
            )
            renderedTaskId = st.taskId
            renderedWidth = DexWindowChromeLayout.width(st.visual)
            renderedMax = st.maximized
            renderedLabel = st.label
            comp.setChromeBitmap(bmp, st.visual.left, st.visual.top)
        } else {
            comp.setChromePosition(st.visual.left, st.visual.top)
        }
        // 标题栏让出的窗口位置立刻同步给壁纸合成器，拖动/缩放期间不会出现旧窗口矩形漏出壁纸。
        DexDisplayState.setFreeformBounds(st.content)
        comp.requestRender()
    }

    /**
     * 宿主触摸分发入口（在应用抽屉处理之后、原生 DeX 触摸之前调用）。
     * 返回 true 表示消费；拖动/按钮手势从 DOWN 到 UP 全程消费，避免漏到应用里触发点击。
     */
    fun onTouch(frame: CarTouchFrame): Boolean {
        synchronized(lock) {
            when (frame.masked) {
                MotionEvent.ACTION_DOWN -> {
                    val snap = visible ?: return false
                    val titleHit = DexWindowChromeLayout.hit(
                        snap.visual, snap.titleHeight, frame.x, frame.y, snap.maximized,
                    )
                    gestureTaskId = snap.taskId
                    gestureDownX = frame.x
                    gestureDownY = frame.y
                    gestureStartVisual = snap.visual
                    gestureMoved = false
                    gestureResizeEdge = DexWindowChromeLayout.Hit.NONE
                    gestureButtonHit = DexWindowChromeLayout.Hit.NONE
                    // 标题栏按钮（全屏/窗口、最小化、关闭）优先，不能当成右上角缩放区。
                    if (titleHit.isButton) {
                        gesture = Gesture.BUTTON
                        gestureButtonHit = titleHit
                        return true
                    }
                    val resize = DexWindowChromeLayout.resizeHit(
                        snap.visual, snap.titleHeight, frame.x, frame.y, snap.maximized,
                    )
                    if (resize.isResize) {
                        gesture = Gesture.RESIZE
                        gestureResizeEdge = resize
                        return true
                    }
                    if (titleHit != DexWindowChromeLayout.Hit.DRAG) return false
                    gesture = Gesture.DRAG
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    if (gesture == Gesture.NONE) return false
                    if (gesture == Gesture.DRAG) {
                        val snap = visible
                        val st = states[gestureTaskId]
                        val start = gestureStartVisual
                        if (snap != null && st != null && start != null && snap.taskId == gestureTaskId &&
                            !st.failed && !st.maximized
                        ) {
                            val dx = frame.x - gestureDownX
                            val dy = frame.y - gestureDownY
                            if (!gestureMoved && kotlin.math.abs(dx) + kotlin.math.abs(dy) > 4) {
                                gestureMoved = true
                            }
                            if (gestureMoved) {
                                val moved = DexWindowChromeLayout.moveVisual(
                                    start, dx, dy, st.screenW, st.screenH, st.barPx, st.titleHeight,
                                    st.minWidth, st.maxNormalWidth,
                                )
                                if (moved != st.visual) {
                                    st.visual = moved
                                    st.content = DexWindowChromeLayout.contentFromVisual(moved, st.titleHeight)
                                    st.expectedContent = st.content
                                    st.maximized = false
                                    st.updatedAt = SystemClock.uptimeMillis()
                                    publishLocked(st, forceBitmap = false)
                                    enqueueResizeLocked(ResizeRequest(st.taskId, st.content, "drag_move"))
                                }
                            }
                        }
                    } else if (gesture == Gesture.RESIZE) {
                        val snap = visible
                        val st = states[gestureTaskId]
                        val start = gestureStartVisual
                        val edge = gestureResizeEdge
                        if (snap != null && st != null && start != null && snap.taskId == gestureTaskId &&
                            !st.failed && !st.maximized && edge.isResize
                        ) {
                            val dx = frame.x - gestureDownX
                            val dy = frame.y - gestureDownY
                            if (!gestureMoved && kotlin.math.abs(dx) + kotlin.math.abs(dy) > 3) {
                                gestureMoved = true
                            }
                            if (gestureMoved) {
                                val resized = DexWindowChromeLayout.resizeVisual(
                                    start, edge, dx, dy, st.screenW, st.screenH, st.barPx, st.titleHeight,
                                    st.minWidth, st.maxNormalWidth,
                                )
                                if (resized != st.visual) {
                                    st.visual = resized
                                    st.content = DexWindowChromeLayout.contentFromVisual(resized, st.titleHeight)
                                    st.expectedContent = st.content
                                    st.maximized = false
                                    st.updatedAt = SystemClock.uptimeMillis()
                                    publishLocked(st, forceBitmap = false)
                                    enqueueResizeLocked(ResizeRequest(st.taskId, st.content, "resize_move"))
                                }
                            }
                        }
                    }
                    return true
                }
                MotionEvent.ACTION_UP -> {
                    if (gesture == Gesture.NONE) return false
                    if (gesture == Gesture.BUTTON) {
                        val snap = visible
                        if (snap != null && snap.taskId == gestureTaskId &&
                            kotlin.math.abs(frame.x - gestureDownX) <= 16 &&
                            kotlin.math.abs(frame.y - gestureDownY) <= 16
                        ) {
                            val hit = DexWindowChromeLayout.hit(
                                snap.visual, snap.titleHeight, frame.x, frame.y, snap.maximized,
                            )
                            if (hit == gestureButtonHit) {
                                when (hit) {
                                    DexWindowChromeLayout.Hit.MAXIMIZE,
                                    DexWindowChromeLayout.Hit.RESTORE -> toggleMaximizeLocked(snap.taskId)
                                    DexWindowChromeLayout.Hit.MINIMIZE -> minimizeLocked(snap.taskId)
                                    DexWindowChromeLayout.Hit.CLOSE -> closeLocked(snap.taskId)
                                    else -> Unit
                                }
                            }
                        }
                    } else if (gesture == Gesture.DRAG) {
                        val st = states[gestureTaskId]
                        if (st != null && gestureMoved && !st.failed) {
                            st.updatedAt = SystemClock.uptimeMillis()
                            DexWindowProfiles.saveVisual(st.packageName, st.visual, st.screenW, st.screenH)
                            enqueueResizeLocked(ResizeRequest(st.taskId, st.content, "drag_end"))
                            DexCarRepo.log(
                                "DEX: window_chrome drag_end task=${st.taskId} visual=${st.visual} content=${st.content}",
                            )
                        }
                    } else if (gesture == Gesture.RESIZE) {
                        val st = states[gestureTaskId]
                        if (st != null && gestureMoved && !st.failed) {
                            st.updatedAt = SystemClock.uptimeMillis()
                            st.restoreVisual = st.visual
                            DexWindowProfiles.saveVisual(st.packageName, st.visual, st.screenW, st.screenH)
                            enqueueResizeLocked(ResizeRequest(st.taskId, st.content, "resize_end"))
                            DexCarRepo.log(
                                "DEX: window_chrome resize_end task=${st.taskId} edge=$gestureResizeEdge " +
                                    "visual=${st.visual} content=${st.content}",
                            )
                        }
                    }
                    clearGestureLocked()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> {
                    if (gesture == Gesture.NONE) return false
                    if (gesture == Gesture.DRAG && gestureMoved) {
                        val st = states[gestureTaskId]
                        if (st != null && !st.failed) {
                            st.updatedAt = SystemClock.uptimeMillis()
                            DexWindowProfiles.saveVisual(st.packageName, st.visual, st.screenW, st.screenH)
                            enqueueResizeLocked(ResizeRequest(st.taskId, st.content, "drag_cancel"))
                        }
                    } else if (gesture == Gesture.RESIZE && gestureMoved) {
                        val st = states[gestureTaskId]
                        if (st != null && !st.failed) {
                            st.updatedAt = SystemClock.uptimeMillis()
                            st.restoreVisual = st.visual
                            DexWindowProfiles.saveVisual(st.packageName, st.visual, st.screenW, st.screenH)
                            enqueueResizeLocked(ResizeRequest(st.taskId, st.content, "resize_cancel"))
                            DexCarRepo.log(
                                "DEX: window_chrome resize_cancel task=${st.taskId} edge=$gestureResizeEdge " +
                                    "visual=${st.visual} content=${st.content}",
                            )
                        }
                    }
                    clearGestureLocked()
                    return true
                }
                MotionEvent.ACTION_POINTER_DOWN, MotionEvent.ACTION_POINTER_UP -> {
                    return gesture != Gesture.NONE
                }
                else -> return gesture != Gesture.NONE
            }
        }
    }

    private fun clearGestureLocked() {
        gesture = Gesture.NONE
        gestureTaskId = -1
        gestureStartVisual = null
        gestureResizeEdge = DexWindowChromeLayout.Hit.NONE
        gestureButtonHit = DexWindowChromeLayout.Hit.NONE
        gestureMoved = false
    }

    private fun toggleMaximizeLocked(taskId: Int) {
        val st = states[taskId] ?: return
        if (st.failed) return
        val titleH = st.titleHeight
        val wasMaximized = st.maximized
        if (!wasMaximized) {
            st.restoreVisual = st.visual
            DexWindowProfiles.saveVisual(st.packageName, st.visual, st.screenW, st.screenH)
            val maxVisual = DexWindowChromeLayout.maxVisual(st.screenW, st.screenH, st.barPx)
            st.visual = maxVisual
            st.content = DexWindowChromeLayout.contentFromVisual(maxVisual, titleH)
            st.maximized = true
        } else {
            val restored = DexWindowChromeLayout.restoreVisual(
                st.restoreVisual, st.screenW, st.screenH, st.barPx, titleH,
                st.minWidth, st.maxNormalWidth,
            )
            st.visual = restored
            st.content = DexWindowChromeLayout.contentFromVisual(restored, titleH)
            st.maximized = false
            DexWindowProfiles.saveVisual(st.packageName, st.visual, st.screenW, st.screenH)
        }
        st.expectedContent = st.content
        st.updatedAt = SystemClock.uptimeMillis()
        publishLocked(st, forceBitmap = true)
        enqueueResizeLocked(ResizeRequest(taskId, st.content, if (st.maximized) "maximize" else "restore"))
        DexCarRepo.log(
            "DEX: window_chrome ${if (st.maximized) "maximize" else "restore"} task=$taskId " +
                "visual=${st.visual} content=${st.content}",
        )
    }

    /** 最小化到任务栏：任务保留在最近任务里，桌面露出；任务栏点该应用可还原。 */
    private fun minimizeLocked(taskId: Int) {
        val st = states[taskId] ?: return
        if (st.failed) return
        if (!minimizingTasks.add(taskId)) return
        DexWindowProfiles.saveVisual(st.packageName, st.visual, st.screenW, st.screenH)
        scope.launch {
            val ok = runCatching { DexTaskBinder.minimizeTask(taskId) }.getOrDefault(false)
            minimizingTasks.remove(taskId)
            DexCarRepo.log("DEX: window_chrome minimize task=$taskId ok=$ok")
            if (ok) DexLockTaskbar.requestRefresh()
        }
    }

    /** 关闭窗口：从最近任务里移除该任务，并把当前常规尺寸记住。 */
    private fun closeLocked(taskId: Int) {
        val st = states[taskId] ?: return
        if (st.failed) return
        if (!closingTasks.add(taskId)) return
        DexWindowProfiles.saveVisual(st.packageName, st.visual, st.screenW, st.screenH)
        scope.launch {
            val ok = runCatching { DexWindowControl.removeTask(taskId) }.getOrDefault(false)
            DexCarRepo.log("DEX: window_chrome close task=$taskId ok=$ok")
            if (ok) {
                kotlinx.coroutines.delay(250L)
                DexLockTaskbar.requestRefresh()
            }
            closingTasks.remove(taskId)
            synchronized(lock) {
                states.remove(taskId)
                if (visible?.taskId == taskId && ok) hideLocked("close")
            }
        }
    }

    private fun resizeCommand(req: ResizeRequest): String =
        "am task resize ${req.taskId} ${req.bounds.left} ${req.bounds.top} ${req.bounds.right} ${req.bounds.bottom}"

    private fun enqueueResizeLocked(req: ResizeRequest) {
        ensureWorker()
        resizeChannel.trySend(req)
    }

    private fun ensureWorker() {
        if (!workerStarted.compareAndSet(false, true)) return
        scope.launch {
            for (req in resizeChannel) {
                val result = runCatching { ShizukuTools.exec(resizeCommand(req), 3_000) }.getOrNull()
                val ok = result != null && result.code == 0
                if (!ok || (req.reason != "drag_move" && req.reason != "resize_move")) {
                    DexCarRepo.log(
                        "DEX: window_chrome resize why=${req.reason} task=${req.taskId} bounds=${req.bounds} " +
                            "exit=${result?.code} err=${result?.err?.trim()?.take(80)}",
                    )
                }
            }
        }
    }
}