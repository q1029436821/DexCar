package io.github.q1029436821.dexcar.carui

import kotlin.math.abs

/** 三星 DeX 任务栏左下角三键导航：由宿主显式处理（返回键只发单次 BACK，不连坐双击退出）。 */
internal enum class DexTaskbarNav { RECENTS, HOME, BACK }

/**
 * 1280x720 与 1920x1080 的 DeX 任务栏左侧三键网格实测一致：
 * 多任务中心 x≈53、主页 x≈103、返回 x≈153，每格约 50px。
 * 现在三键都统一识别：Home/Recents/Back 由宿主分别拉起桌面、多任务中心和单次返回；
 * 多任务中心卡在最前时由宿主先按 BACK 关闭，避免所有任务栏点击被拦截。
 */
internal fun dexTaskbarNavAt(x: Int): DexTaskbarNav? = when (x) {
    in 0 until 78 -> DexTaskbarNav.RECENTS
    in 78 until 128 -> DexTaskbarNav.HOME
    in 128 until 182 -> DexTaskbarNav.BACK
    else -> null
}

/**
 * 车机底部触摸是否应走宿主任务栏分发。
 *
 * - y 必须在底栏带内；
 * - 锁屏补位任务栏激活时整条底栏（三键 + 右侧图标）都由宿主接管，不依赖原生任务栏状态；
 * - 通知/媒体面板打开时只有左下三键归宿主，右侧必须留给面板内容走原生触摸：
 *   之前 `dexOverlayNative` 把整条底栏都截成任务栏鼠标点击，导致媒体控制被当鼠标事件，
 *   点暂停会跳到下一首。
 * - 面板关闭时底栏整条都按任务栏处理。
 */
internal fun shouldRouteBottomBar(
    inBarY: Boolean,
    lockTaskbarActive: Boolean,
    dexOverlayNative: Boolean,
    shadeVisible: Boolean,
    navColumn: Boolean,
): Boolean = inBarY && (lockTaskbarActive || !shadeVisible || navColumn)

/**
 * DeX 投屏的触摸状态机（纯逻辑，不依赖 Android / Shizuku，可直接跑 JVM 单元测试）。
 *
 * 把「这一帧该怎么处理」的判定从 CarUiCaster.CastTouchListener 里抽出来：
 * - 应用区：原生 DOWN / MOVE / UP / CANCEL 原样下发
 * - DeX 桌面：Launcher 只认鼠标，单击 / 双击翻译成鼠标左键，长按翻成右键菜单
 * - 任务栏：Launcher 同样忽略注入触摸、只认鼠标，单击翻译成鼠标左键，不再下发原生 DOWN
 *
 * 不变量：凡是返回 [Action.Pass] 的原生触摸，系统侧一定有对应的起始 DOWN：
 * - 应用区：DOWN 本身就是 Pass
 * - 桌面/任务栏：只有拖动超出阈值、补发 [Action.SyntheticDown] 之后才开始 Pass
 * 被吞掉起始 DOWN 的手势（桌面/任务栏点击、多指）剩余事件全部吞掉，不产生孤立 MOVE/UP/CANCEL。
 *
 * 状态机只产出动作 [Action]，由宿主执行（注入 / 延时任务 / 日志）。时间由调用方传入（毫秒）。
 */
internal class DexTouchStateMachine(
    private val longPressDelayMs: Long = LONG_PRESS_DELAY_MS,
    private val moveSlopPx: Int = MOVE_SLOP_PX,
    private val mouseTapTimeoutMs: Long = MOUSE_TAP_TIMEOUT_MS,
    private val doubleTapTimeoutMs: Long = DOUBLE_TAP_TIMEOUT_MS,
    private val doubleTapSlopPx: Int = DOUBLE_TAP_SLOP_PX,
) {
    companion object {
        const val LONG_PRESS_DELAY_MS = 550L
        const val MOVE_SLOP_PX = 24
        const val MOUSE_TAP_TIMEOUT_MS = 700L
        const val DOUBLE_TAP_TIMEOUT_MS = 350L
        const val DOUBLE_TAP_SLOP_PX = 40

        // 与 android.view.MotionEvent.ACTION_* 数值一致，宿主可直接传 frame.masked。
        const val ACTION_DOWN = 0
        const val ACTION_UP = 1
        const val ACTION_MOVE = 2
        const val ACTION_CANCEL = 3
        const val ACTION_POINTER_DOWN = 5
        const val ACTION_POINTER_UP = 6
    }

    /** 一帧触摸输入。 */
    data class Event(
        val action: Int,
        val pointerCount: Int,
        val x: Int,
        val y: Int,
        val time: Long,
        val desktopVisible: Boolean = false,
        val inTaskbar: Boolean = false,
        val overlayContains: Boolean = false,
    )

    /** 状态机给出的动作，宿主按顺序执行。 */
    sealed interface Action {
        /** 原样下发这一帧原生触摸（宿主使用 [downTime] 作为 downTime）。 */
        data object Pass : Action
        /** 桌面/任务栏吞掉的原生 DOWN，在拖动开始时补发。 */
        data class SyntheticDown(val x: Int, val y: Int) : Action
        /** 鼠标左键点击；double=true 表示这是双击的第二下。 */
        data class MouseClick(val x: Int, val y: Int, val double: Boolean) : Action
        /** 任务栏单击，宿主走鼠标左键注入（SpikeShell.mouseClick）。 */
        data class TaskbarTap(val x: Int, val y: Int) : Action
        /** 长按触发：宿主分阶段发 hover / 右键；异步结果必须带上 [gestureId] 回传。 */
        data class LongPress(val gestureId: Long, val x: Int, val y: Int) : Action
        data object ScheduleLongPress : Action
        data object CancelLongPress : Action
    }

    private enum class Mode { APP, DESKTOP, TASKBAR }

    /** 当前手势的 downTime；同一次手势的 DOWN / MOVE / UP 共用它。 */
    var downTime: Long = 0L
        private set

    /** 每一轮手势的编号，每次 ACTION_DOWN 递增；异步回调据此判断结果是否已过期。 */
    var gestureId: Long = 0L
        private set

    private var mode = Mode.APP
    private var multiPointerSeen = false
    private var down = false
    private var pressPending = false
    private var fired = false
    /**
     * 长按已触发、等待 hover/右键注入的那次手势编号（0 表示没有待注入的右键）。
     * 与 [gestureId] 不同：手指干净抬起后它仍然保留，直到右键结果回传、新手势开始、
     * 多指/明显移动/CANCEL、或监听器退役。
     */
    private var pendingSecondaryId = 0L
    private var downX = 0
    private var downY = 0
    private var mouseTap = false
    private var taskbarTap = false
    private var mouseTapAt = 0L
    private var lastTapAt = 0L
    private var lastTapX = 0
    private var lastTapY = 0

    val gestureActive: Boolean get() = down
    val longPressFired: Boolean get() = fired

    /**
     * 这次长按（右键）是否仍待注入。
     * 长按已经触发（手指按满 550ms）后，即使手指随后干净抬起，右键仍允许在 hover
     * 等待窗口内完成：桌面路径吞掉了原生触摸流，抬手不会向系统发出任何事件，用户
     * “按到菜单触发就松手”的常见手感也能弹出右键菜单。新手势 DOWN、多指、明显移动、
     * CANCEL 或监听器退役都会让它失效。
     */
    fun isLongPressCurrent(id: Long): Boolean = id != 0L && id == pendingSecondaryId

    fun onFrame(e: Event): List<Action> {
        val out = ArrayList<Action>(4)
        when (e.action) {
            ACTION_DOWN -> {
                gestureId++
                pendingSecondaryId = 0L
                downTime = e.time
                out += Action.CancelLongPress
                // 悬浮控制条自己的按钮/拖动不能被“长按=右键”截走。
                down = e.pointerCount == 1 && !e.overlayContains
                pressPending = false
                multiPointerSeen = false
                fired = false
                downX = e.x
                downY = e.y
                // 任务栏单击：三星任务栏忽略注入触摸、只认鼠标，宿主改用 SpikeShell.mouseClick，
                // 因此这次不把原生 DOWN 下发，否则会变成两次点击。
                taskbarTap = e.pointerCount == 1 && e.inTaskbar
                // DeX 桌面同样忽略注入触摸，只认鼠标：单击/双击/长按全部走鼠标语义，
                // 原生 DOWN 也不下发，避免触摸和鼠标两套事件打架。
                mouseTap = e.pointerCount == 1 && e.desktopVisible && !e.inTaskbar
                mode = when {
                    taskbarTap -> Mode.TASKBAR
                    mouseTap -> Mode.DESKTOP
                    else -> Mode.APP
                }
                mouseTapAt = e.time
                if (mode == Mode.APP) out += Action.Pass
                // 只有 DeX 桌面才把长按翻成右键菜单；应用内的长按保持应用自己的行为。
                pressPending = down && mouseTap
                if (pressPending) out += Action.ScheduleLongPress
            }
            ACTION_MOVE -> {
                val moved = abs(e.x - downX) > moveSlopPx || abs(e.y - downY) > moveSlopPx
                if (fired) {
                    // 右键还没注入时手指明显移动（例如开始滑动）：让待执行的长按请求失效。
                    if (moved) pendingSecondaryId = 0L
                } else {
                    if (moved) {
                        out += Action.CancelLongPress
                        pressPending = false
                        // 之前只吞了 DOWN：一旦变成拖动（桌面滚动、任务栏上滑），
                        // 得把起始 DOWN 补回去，否则这次手势在系统看来是无头事件。
                        if (mouseTap || taskbarTap) {
                            mouseTap = false
                            taskbarTap = false
                            if (!multiPointerSeen) {
                                mode = Mode.APP
                                out += Action.SyntheticDown(downX, downY)
                            }
                        }
                    }
                    // 起始 DOWN 被吞掉的手势（桌面/任务栏点击、多指）不下发孤立 MOVE。
                    if (mode == Mode.APP) out += Action.Pass
                }
            }
            ACTION_UP -> {
                out += Action.CancelLongPress
                if (taskbarTap) {
                    taskbarTap = false
                    out += Action.TaskbarTap(e.x, e.y)
                    clearGesture()
                    return out
                }
                if (mouseTap && e.time - mouseTapAt < mouseTapTimeoutMs) {
                    mouseTap = false
                    // 三星 DeX 桌面是“单击选中、双击打开”，一次点击只发一次左键，
                    // 不再合成双击（合成双击会连带应用内的连点一起变成双击）。
                    val double = e.time - lastTapAt <= doubleTapTimeoutMs &&
                        abs(e.x - lastTapX) <= doubleTapSlopPx &&
                        abs(e.y - lastTapY) <= doubleTapSlopPx
                    out += Action.MouseClick(e.x, e.y, double)
                    if (double) {
                        lastTapAt = 0L
                    } else {
                        lastTapAt = e.time
                        lastTapX = e.x
                        lastTapY = e.y
                    }
                    clearGesture()
                    return out
                }
                mouseTap = false
                taskbarTap = false
                // 只有原生手势（应用区或已补发 DOWN 的拖动）才补 UP；
                // 桌面长按（右键）和多指吞掉的手势都不发送孤立 UP。
                if (mode == Mode.APP && !fired) out += Action.Pass
                // 干净抬手：已经触发且仍有效的长按（pendingSecondaryId）保留，等待右键注入完成后
                // 由 onSecondaryResult 消费；其余状态全部清掉。
                clearGesture()
            }
            ACTION_CANCEL -> {
                out += Action.CancelLongPress
                // 取消手势：待注入的右键一并作废。
                pendingSecondaryId = 0L
                if (taskbarTap) {
                    taskbarTap = false
                    clearGesture()
                    return out
                }
                mouseTap = false
                if (mode == Mode.APP && !fired) out += Action.Pass
                clearGesture()
            }
            else -> {
                if (e.pointerCount > 1) {
                    // 多指按下/抬起：这次手势不再可能是长按，也不再是单击；
                    // 已经触发但还没注入的右键请求也必须失效（即使手指此前已抬起）。
                    multiPointerSeen = true
                    pressPending = false
                    pendingSecondaryId = 0L
                    mouseTap = false
                    taskbarTap = false
                    out += Action.CancelLongPress
                }
                // 起始 DOWN 被吞掉的手势（桌面/任务栏）整段吞掉多指事件，不产生无头事件流；
                // 应用区原生手势照常下发。
                if (mode == Mode.APP && !fired) out += Action.Pass
            }
        }
        return out
    }

    /**
     * 长按定时器到点。仅当当前手势是单指、桌面点击模式、还没触发过时才产出 [Action.LongPress]。
     * 宿主在派发 secondaryClick 之后必须用同一个 gestureId 调用 [onSecondaryResult] 回报结果。
     */
    fun onLongPressTimer(): List<Action> {
        if (!down || fired || !pressPending) return emptyList()
        pressPending = false
        fired = true
        pendingSecondaryId = gestureId
        // 右键已经发出，松手时不能再补一次左键点击，否则菜单刚弹出就被点掉。
        mouseTap = false
        return listOf(Action.LongPress(gestureId, downX, downY))
    }

    /**
     * 回报长按右键的结果。id 不是待注入的那次长按（已开始新手势、多指/明显移动/CANCEL 让请求失效、
     * 监听器已退役）或已经回报过时忽略并返回 false，避免旧手势的异步结果污染状态。
     * 桌面长按没有原生 DOWN，因此这里不再关联任何原生 ACTION_CANCEL。
     */
    fun onSecondaryResult(id: Long, secondaryOk: Boolean): Boolean {
        if (!isLongPressCurrent(id)) return false
        pendingSecondaryId = 0L
        return true
    }

    /** 投屏会话结束 / 监听器退役。之前发出的长按回调（包括抬手后仍在等待的右键）全部失效。 */
    fun reset() {
        pendingSecondaryId = 0L
        clearGesture()
    }

    /** 结束当前手势但保留已经触发、仍有效的待注入右键（由 [onSecondaryResult] 消费）。 */
    private fun clearGesture() {
        mode = Mode.APP
        multiPointerSeen = false
        down = false
        pressPending = false
        fired = false
        mouseTap = false
        taskbarTap = false
    }
}
