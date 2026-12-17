package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Action
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_CANCEL
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_DOWN
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_UP
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine

/** 宿主实际执行系统输入注入的出口（CarUiCaster 用 SpikeShell 实现，测试里用 Fake）。 */
internal interface DexInputExecutor<F> {
    /** 原样下发一帧原生触摸，返回是否注入成功。 */
    fun touch(target: Int, frame: F, downTime: Long): Boolean

    /** 补发桌面/任务栏拖动缺失的起始 DOWN，返回是否注入成功。 */
    fun syntheticDown(target: Int, x: Int, y: Int, downTime: Long): Boolean

    /** DeX 桌面左键点击（异步，不关心结果）。 */
    fun mouseClick(target: Int, x: Int, y: Int, double: Boolean)

    /** 任务栏单击（宿主用鼠标左键注入，异步；DeX 任务栏不认注入触摸）。 */
    fun taskbarTap(target: Int, x: Int, y: Int)

    /** 右键阶段一：鼠标 hover 定位，不按键。 */
    fun mouseHover(target: Int, x: Int, y: Int): Boolean

    /** 右键阶段二：立即按下/抬起右键（不含悬停等待）。 */
    fun secondaryClickButton(target: Int, x: Int, y: Int): Boolean
}

/**
 * 触摸状态机与真实输入注入之间的协调层（纯 Kotlin，无 Android 依赖，可 JVM 单测）。
 *
 * 线程约定：状态机的全部修改（[onFrame]、[onLongPressTimer]、[reset]）都必须在宿主的同一个
 * 串行线程（主线程）上调用；[post] 必须把任务投递到该线程执行。长按右键的「校验 + 注入」
 * 通过 [post] 整块投递，因此校验和实际注入之间不会有其他手势事件插入。
 *
 * 生命周期约定：宿主的 `retire()` 必须通过 [markRetired] 在 [lifecycleLock] 内置位退役标记。
 * 最终校验、右键注入、退役标记共用这一把锁：谁先取得执行权谁先完成整个操作。
 * - 若主线程任务先拿到锁：校验通过后注入在临界区内完成，retire 的退役标记会等注入结束才置位
 * - 若 retire 先拿到锁：退役标记先完成，随后主线程任务在锁内校验必失败，不会注入
 * 不会出现「校验已通过但退役标记在注入前刚被置位」的中间状态。
 *
 * 职责：
 * - 执行 [DexTouchStateMachine] 产出的动作
 * - 维护 `nativeOpen`：只有成功注入的 DOWN（Pass 的 DOWN 或 SyntheticDown）之后，
 *   才允许下发同一手势的 MOVE / UP / CANCEL；DOWN 注入失败则整个手势剩余事件吞掉
 * - 桌面长按右键分阶段执行：hover → 可取消等待（[hoverHoldMs]）→ 重新校验手势 → 右键按键；
 *   每个阶段都带 gestureId 校验，过期手势不会再产生系统输入副作用
 */
internal class DexTouchController<F : Any>(
    private val executor: DexInputExecutor<F>,
    private val scope: CoroutineScope,
    private val post: (() -> Unit) -> Unit,
    private val isTargetActive: (Int) -> Boolean,
    private val scheduleLongPress: () -> Unit,
    private val cancelLongPress: () -> Unit,
    private val log: (String) -> Unit = {},
    private val hoverDelayMs: Long = HOVER_DELAY_MS,
    private val hoverHoldMs: Long = HOVER_HOLD_MS,
) {
    companion object {
        const val HOVER_DELAY_MS = 25L
        const val HOVER_HOLD_MS = 250L
    }

    private val machine = DexTouchStateMachine()

    /** 生命周期锁：主线程的「最终校验 + 右键注入」与宿主的退役标记互斥，谁先取得谁先完成。 */
    private val lifecycleLock = Any()

    /** 系统侧原生触摸序列是否由一次成功注入的 DOWN（或 SyntheticDown）打开。 */
    var nativeOpen: Boolean = false
        private set

    private var target = 0

    val gestureActive: Boolean get() = machine.gestureActive
    val longPressFired: Boolean get() = machine.longPressFired

    fun onFrame(displayId: Int, event: DexTouchStateMachine.Event, frame: F) {
        if (displayId <= 0) return
        target = displayId
        for (action in machine.onFrame(event)) {
            handle(displayId, event, frame, action)
        }
        if (event.action == ACTION_UP || event.action == ACTION_CANCEL) nativeOpen = false
    }

    /** 长按定时器到点（宿主主线程调用）。 */
    fun onLongPressTimer() {
        val displayId = target
        if (displayId <= 0) return
        for (action in machine.onLongPressTimer()) {
            if (action !is Action.LongPress) continue
            log("DEX: longPress display=$displayId at=${action.x},${action.y}")
            beginLongPress(displayId, action)
        }
    }

    /** 投屏会话结束 / 监听器退役：原生序列视为关闭，待执行的长按请求全部失效。 */
    fun reset() {
        nativeOpen = false
        target = 0
        machine.reset()
    }

    /**
     * 宿主 `retire()` 在此执行：退役标记的置位（以及随后的 reset / 取消投递）与主线程的
     * 「最终校验 + 右键注入」共用 [lifecycleLock]。调用方可能在任意线程调用。
     */
    fun markRetired(retire: () -> Unit) {
        synchronized(lifecycleLock) { retire() }
    }

    fun isLongPressCurrent(id: Long): Boolean = machine.isLongPressCurrent(id)

    private fun handle(displayId: Int, event: DexTouchStateMachine.Event, frame: F, action: Action) {
        when (action) {
            Action.Pass -> when (event.action) {
                ACTION_DOWN -> {
                    val ok = executor.touch(displayId, frame, machine.downTime)
                    nativeOpen = ok
                    if (!ok) log("DEX: touch display=$displayId DOWN 注入失败，吞掉本手势后续事件")
                }
                else -> {
                    if (!nativeOpen) {
                        log("DEX: touch display=$displayId action=${event.action} 没有成功注入的 DOWN，吞掉")
                        return
                    }
                    val ok = executor.touch(displayId, frame, machine.downTime)
                    if (!ok) log("DEX: touch display=$displayId action=${event.action} 注入失败")
                }
            }
            is Action.SyntheticDown -> {
                val ok = executor.syntheticDown(displayId, action.x, action.y, machine.downTime)
                nativeOpen = ok
                if (!ok) log("DEX: syntheticDown display=$displayId 注入失败，吞掉本手势后续事件")
            }
            is Action.MouseClick -> executor.mouseClick(displayId, action.x, action.y, action.double)
            is Action.TaskbarTap -> executor.taskbarTap(displayId, action.x, action.y)
            is Action.LongPress -> Unit
            Action.ScheduleLongPress -> scheduleLongPress()
            Action.CancelLongPress -> cancelLongPress()
        }
    }

    /**
     * 桌面长按（右键）分阶段执行。每一段「校验 → 注入」都必须是同一个主线程任务里的一整块：
     * 1. 短延迟后在主线程任务内：校验手势仍有效 → hover 定位（不按键）
     * 2. 可取消等待 hoverHoldMs（协程 delay，不占用主线程，也不占用 Shell 锁）
     * 3. 主线程任务内一次性完成：再次校验手势 → 同步注入右键按键 → 消费结果（onSecondaryResult）
     *
     * 状态机只在主线程被修改（onFrame / onLongPressTimer / reset 都由主线程进入），
     * 所以最终校验和执行之间没有「回到 IO 线程再注入」的窗口：松手、多指、移动、
     * 新手势、Listener 退役只能排在这个任务之前（校验失败，不注入）或之后（注入已属于有效手势）。
     */
    private fun beginLongPress(displayId: Int, action: Action.LongPress) {
        val id = action.gestureId
        val x = action.x
        val y = action.y
        scope.launch {
            delay(hoverDelayMs)
            val hovered = onMain {
                synchronized(lifecycleLock) {
                    if (!isCurrent(displayId, id)) {
                        log("DEX: longPress display=$displayId 已过期，放弃右键注入")
                        false
                    } else {
                        val ok = executor.mouseHover(displayId, x, y)
                        if (!ok && machine.onSecondaryResult(id, false)) {
                            log("DEX: secondaryClick display=$displayId hover 失败")
                        }
                        ok
                    }
                }
            }
            if (!hovered) return@launch
            delay(hoverHoldMs)
            onMain {
                synchronized(lifecycleLock) {
                    if (!isCurrent(displayId, id)) {
                        log("DEX: longPress display=$displayId 等待期间已过期，不注入右键")
                        return@synchronized
                    }
                    // 临界区内连续完成：校验已通过 → 注入 → 消费结果。
                    // retire() 的退役标记也要拿这把锁：它先拿到则上面的校验必失败；
                    // 本任务先拿到则注入完整结束后 retire 才会置位。
                    val ok = executor.secondaryClickButton(displayId, x, y)
                    if (!machine.onSecondaryResult(id, ok)) {
                        log("DEX: secondaryClick display=$displayId 结果已过期，丢弃")
                    } else if (ok) {
                        log("DEX: secondaryClick display=$displayId OK")
                    } else {
                        log("DEX: secondaryClick display=$displayId failed")
                    }
                }
            }
        }
    }

    /** 必须在主线程（串行边界）调用：目标仍活跃且这次长按仍属于当前手势、尚未失效。 */
    private fun isCurrent(displayId: Int, id: Long): Boolean =
        isTargetActive(displayId) && machine.isLongPressCurrent(id)

    /** 把一整块「校验 + 注入」投递到主线程执行并挂起等待完成，不会把检查结果带回 IO 线程再执行。 */
    private suspend fun <T> onMain(block: () -> T): T = suspendCancellableCoroutine { cont ->
        post {
            val result = runCatching(block)
            result.exceptionOrNull()?.let { log("DEX: 主线程输入任务异常 ${it.message}") }
            cont.resumeWith(result)
        }
    }
}
