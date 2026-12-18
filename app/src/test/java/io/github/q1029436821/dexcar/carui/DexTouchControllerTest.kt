package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_CANCEL
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_DOWN
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_MOVE
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_POINTER_DOWN
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_UP
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Event
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

@OptIn(ExperimentalCoroutinesApi::class)
class DexTouchControllerTest {

    private class FakeExecutor : DexInputExecutor<String> {
        val calls = mutableListOf<String>()
        val touchResults = ArrayDeque<Boolean>()
        var syntheticResult = true
        var hoverResult = true
        var buttonResult = true
        var onButton: (() -> Unit)? = null

        override fun touch(target: Int, frame: String, downTime: Long): Boolean {
            val ok = if (touchResults.isNotEmpty()) touchResults.removeFirst() else true
            calls += "touch $frame downTime=$downTime ok=$ok"
            return ok
        }

        override fun syntheticDown(target: Int, x: Int, y: Int, downTime: Long): Boolean {
            calls += "synthetic $x,$y downTime=$downTime ok=$syntheticResult"
            return syntheticResult
        }

        override fun mouseClick(target: Int, x: Int, y: Int, double: Boolean) {
            calls += "click $x,$y double=$double"
        }

        override fun taskbarTap(target: Int, x: Int, y: Int) {
            calls += "taskbar $x,$y"
        }

        override fun mouseHover(target: Int, x: Int, y: Int): Boolean {
            calls += "hover $x,$y ok=$hoverResult"
            return hoverResult
        }

        override fun secondaryClickButton(target: Int, x: Int, y: Int): Boolean {
            calls += "button $x,$y ok=$buttonResult"
            onButton?.invoke()
            return buttonResult
        }
    }

    private class Harness(scope: CoroutineScope) {
        val exec = FakeExecutor()
        var active = true
        var scheduled = 0
        var cancelled = 0
        val logs = mutableListOf<String>()
        val controller = DexTouchController(
            executor = exec,
            scope = scope,
            post = { block -> scope.launch { block() } },
            isTargetActive = { active },
            scheduleLongPress = { scheduled++ },
            cancelLongPress = { cancelled++ },
            log = { logs += it },
        )
    }

    private fun down(x: Int, y: Int, t: Long, desktop: Boolean = false, taskbar: Boolean = false, overlay: Boolean = false) =
        Event(ACTION_DOWN, 1, x, y, t, desktop, taskbar, overlay)

    private fun move(x: Int, y: Int, t: Long, desktop: Boolean = false, taskbar: Boolean = false, pointers: Int = 1) =
        Event(ACTION_MOVE, pointers, x, y, t, desktop, taskbar)

    private fun up(x: Int, y: Int, t: Long, desktop: Boolean = false, taskbar: Boolean = false) =
        Event(ACTION_UP, 1, x, y, t, desktop, taskbar)

    private fun cancel(t: Long, desktop: Boolean = false) = Event(ACTION_CANCEL, 1, 0, 0, t, desktop)

    private fun pointerDown(x: Int, y: Int, t: Long, desktop: Boolean = false) =
        Event(ACTION_POINTER_DOWN, 2, x, y, t, desktop)

    @Test
    fun `原生 DOWN 成功后 MOVE UP 原样下发并共用 downTime`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(100, 200, 1000), "D0")
        h.controller.onFrame(70, move(110, 210, 1050), "M0")
        h.controller.onFrame(70, up(110, 210, 1100), "U0")
        assertEquals(
            listOf(
                "touch D0 downTime=1000 ok=true",
                "touch M0 downTime=1000 ok=true",
                "touch U0 downTime=1000 ok=true",
            ),
            h.exec.calls,
        )
        assertTrue(h.controller.nativeOpen.not())
    }

    @Test
    fun `原生 DOWN 注入失败后吞掉同手势 MOVE UP CANCEL`() = runTest {
        val h = Harness(this)
        h.exec.touchResults.add(false)
        h.controller.onFrame(70, down(100, 200, 1000), "D0")
        h.controller.onFrame(70, move(110, 210, 1050), "M0")
        h.controller.onFrame(70, up(110, 210, 1100), "U0")
        assertEquals(listOf("touch D0 downTime=1000 ok=false"), h.exec.calls)
        assertFalse(h.controller.nativeOpen)

        // 下一次 DOWN 成功后恢复正常
        h.controller.onFrame(70, down(100, 200, 2000), "D1")
        h.controller.onFrame(70, up(100, 200, 2100), "U1")
        assertEquals(
            listOf(
                "touch D0 downTime=1000 ok=false",
                "touch D1 downTime=2000 ok=true",
                "touch U1 downTime=2000 ok=true",
            ),
            h.exec.calls,
        )
    }

    @Test
    fun `原生 DOWN 注入失败后的 CANCEL 也不下发`() = runTest {
        val h = Harness(this)
        h.exec.touchResults.add(false)
        h.controller.onFrame(70, down(100, 200, 1000), "D0")
        h.controller.onFrame(70, cancel(1050), "C0")
        assertEquals(listOf("touch D0 downTime=1000 ok=false"), h.exec.calls)
    }

    @Test
    fun `SyntheticDown 失败后不发送同事件的 MOVE 和后续 UP`() = runTest {
        val h = Harness(this)
        h.exec.syntheticResult = false
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onFrame(70, move(340, 400, 1100, desktop = true), "M1")
        h.controller.onFrame(70, up(340, 400, 1200, desktop = true), "U1")
        assertEquals(listOf("synthetic 300,400 downTime=1000 ok=false"), h.exec.calls)
        assertFalse(h.controller.nativeOpen)
        assertTrue(h.exec.calls.none { it.startsWith("touch") })
    }

    @Test
    fun `SyntheticDown 成功后 MOVE 与 UP 正常下发`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onFrame(70, move(340, 400, 1100, desktop = true), "M1")
        h.controller.onFrame(70, move(360, 400, 1150, desktop = true), "M2")
        h.controller.onFrame(70, up(360, 400, 1200, desktop = true), "U1")
        assertEquals(
            listOf(
                "synthetic 300,400 downTime=1000 ok=true",
                "touch M1 downTime=1000 ok=true",
                "touch M2 downTime=1000 ok=true",
                "touch U1 downTime=1000 ok=true",
            ),
            h.exec.calls,
        )
        assertFalse(h.controller.nativeOpen)
    }

    @Test
    fun `桌面长按成功只发 hover 和右键按键 不发原生触摸或孤立 CANCEL`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onLongPressTimer()
        advanceUntilIdle()
        assertEquals(listOf("hover 300,400 ok=true", "button 300,400 ok=true"), h.exec.calls)

        // 松手后不产生任何原生触摸事件（右键已处理完，桌面手势整段吞掉）
        h.controller.onFrame(70, up(300, 400, 1700, desktop = true), "U0")
        advanceUntilIdle()
        assertEquals(listOf("hover 300,400 ok=true", "button 300,400 ok=true"), h.exec.calls)
        assertTrue(h.exec.calls.none { it.startsWith("touch") })
        assertTrue(h.logs.any { it.contains("secondaryClick display=70 OK") })
        assertFalse(h.controller.longPressFired)
    }

    @Test
    fun `长按触发后立即松手仍完成右键点击 不补原生触摸`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onLongPressTimer()
        // 25ms 延迟内松手：按满 550ms 触发长按后立即抬手是最常见的长按手感，
        // 桌面路径吞掉了原生触摸流，抬手不产生任何系统事件，右键仍应完成。
        h.controller.onFrame(70, up(300, 400, 1555, desktop = true), "U0")
        advanceUntilIdle()
        assertEquals(listOf("hover 300,400 ok=true", "button 300,400 ok=true"), h.exec.calls)
        assertTrue(h.logs.any { it.contains("secondaryClick display=70 OK") })
        assertFalse(h.controller.longPressFired)
        assertTrue(h.exec.calls.none { it.startsWith("touch") })
    }

    @Test
    fun `hover 等待期间松手仍注入右键`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onLongPressTimer()
        advanceTimeBy(30)
        runCurrent()
        assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)

        h.controller.onFrame(70, up(300, 400, 1350, desktop = true), "U0")
        advanceUntilIdle()
        assertEquals(listOf("hover 300,400 ok=true", "button 300,400 ok=true"), h.exec.calls)
        assertTrue(h.logs.any { it.contains("secondaryClick display=70 OK") })
    }

    @Test
    fun `hover 等待期间多指按下不注入右键`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onLongPressTimer()
        advanceTimeBy(30)
        runCurrent()
        assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)

        h.controller.onFrame(70, pointerDown(320, 420, 1300, desktop = true), "P0")
        advanceUntilIdle()
        assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)
        assertTrue(h.logs.any { it.contains("等待期间已过期") })
    }

    @Test
    fun `hover 等待期间手指移动超过阈值不注入右键`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onLongPressTimer()
        advanceTimeBy(30)
        runCurrent()
        assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)

        h.controller.onFrame(70, move(380, 400, 1300, desktop = true), "M0")
        advanceUntilIdle()
        assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)
        assertTrue(h.logs.any { it.contains("等待期间已过期") })
    }

    @Test
    fun `hover 等待期间开始新手势 旧请求不注入右键 新手势正常`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onLongPressTimer()
        advanceTimeBy(30)
        runCurrent()
        assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)

        // 旧手势还没等到 250ms，新手势已经开始
        h.controller.onFrame(70, down(500, 600, 1400, desktop = true), "D1")
        advanceUntilIdle()
        assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)
        assertTrue(h.logs.any { it.contains("等待期间已过期") })

        // 新手势的长按正常执行
        h.controller.onLongPressTimer()
        advanceUntilIdle()
        assertEquals(
            listOf("hover 300,400 ok=true", "hover 500,600 ok=true", "button 500,600 ok=true"),
            h.exec.calls,
        )
    }

    @Test
    fun `Listener 退役后不注入右键`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onLongPressTimer()
        advanceTimeBy(30)
        runCurrent()
        assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)

        h.active = false
        h.controller.reset()
        advanceUntilIdle()
        assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)
        assertTrue(h.logs.any { it.contains("等待期间已过期") })
    }

    @Test
    fun `退役发生在长按触发之前则不产生任何输入`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onLongPressTimer()
        h.active = false
        h.controller.reset()
        advanceUntilIdle()
        assertTrue(h.exec.calls.isEmpty())
    }

    @Test
    fun `hover 失败时不注入右键并记录失败`() = runTest {
        val h = Harness(this)
        h.exec.hoverResult = false
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onLongPressTimer()
        advanceUntilIdle()
        assertEquals(listOf("hover 300,400 ok=false"), h.exec.calls)
        assertTrue(h.logs.any { it.contains("hover 失败") })
    }

    @Test
    fun `右键按键注入失败时记录 failed 并消费手势 松手不再有新注入`() = runTest {
        val h = Harness(this)
        h.exec.buttonResult = false
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onLongPressTimer()
        advanceUntilIdle()
        assertEquals(listOf("hover 300,400 ok=true", "button 300,400 ok=false"), h.exec.calls)
        assertTrue(h.logs.any { it.contains("secondaryClick display=70 failed") })
        // 失败结果同样消费掉了这次长按：不会重复注入，松手也不产生原生事件或左键
        assertFalse(h.controller.isLongPressCurrent(1L))
        h.controller.onFrame(70, up(300, 400, 1700, desktop = true), "U0")
        advanceUntilIdle()
        assertEquals(listOf("hover 300,400 ok=true", "button 300,400 ok=false"), h.exec.calls)
    }

    @Test
    fun `右键注入期间到达的新手势排在同一主线程任务之后 结果互不污染`() = runTest {
        val h = Harness(this)
        val testScope = this
        h.exec.onButton = {
            h.exec.onButton = null
            // 右键按键 Binder 调用期间，主线程收到了新手势 DOWN：它只能排在当前任务
            // （校验 + 注入 + 消费结果）结束之后，而不是插进校验和注入之间。
            testScope.launch { h.controller.onFrame(70, down(10, 10, 2000, desktop = true), "NEW") }
        }
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onLongPressTimer()
        advanceUntilIdle()
        assertEquals(
            listOf("hover 300,400 ok=true", "button 300,400 ok=true"),
            h.exec.calls,
        )
        // 旧手势的结果在同一任务内被正常接受，而不是变成过期结果
        assertTrue(h.logs.any { it.contains("secondaryClick display=70 OK") })

        // 新手势状态没有被旧结果污染：长按仍然有效，可正常弹出右键
        h.controller.onLongPressTimer()
        advanceUntilIdle()
        assertEquals(
            listOf(
                "hover 300,400 ok=true",
                "button 300,400 ok=true",
                "hover 10,10 ok=true",
                "button 10,10 ok=true",
            ),
            h.exec.calls,
        )
    }

    @Test
    fun `任务栏单击走 taskbarTap 不发原生触摸`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(50, 700, 1000, taskbar = true), "D0")
        h.controller.onFrame(70, up(50, 700, 1100, taskbar = true), "U0")
        assertEquals(listOf("taskbar 50,700"), h.exec.calls)
    }

    @Test
    fun `桌面单击走 mouseClick 不发原生触摸 第二次为双击`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        h.controller.onFrame(70, up(300, 400, 1100, desktop = true), "U0")
        h.controller.onFrame(70, down(300, 400, 1200, desktop = true), "D1")
        h.controller.onFrame(70, up(300, 400, 1300, desktop = true), "U1")
        assertEquals(listOf("click 300,400 double=false", "click 300,400 double=true"), h.exec.calls)
    }

    @Test
    fun `应用区多指序列完整下发`() = runTest {
        val h = Harness(this)
        h.controller.onFrame(70, down(100, 200, 1000), "D0")
        h.controller.onFrame(70, Event(ACTION_POINTER_DOWN, 2, 120, 220, 1050), "P0")
        h.controller.onFrame(70, Event(3, 2, 0, 0, 1100), "C0")
        assertEquals(
            listOf(
                "touch D0 downTime=1000 ok=true",
                "touch P0 downTime=1000 ok=true",
                "touch C0 downTime=1000 ok=true",
            ),
            h.exec.calls,
        )
        assertFalse(h.controller.nativeOpen)
    }

    /**
     * 模拟真实线程模型：协程跑在独立线程池（Dispatchers.Default），
     * 「主线程」是测试线程 + 手动队列——只有调用方显式执行 runNext() 时主线程才会处理一个任务。
     * 这样可以在「最终校验任务已经排进主线程队列」与「它真正执行」之间精确插入手势事件，
     * 验证最终校验与右键注入是同一个主线程任务里不可分割的一整块。
     */
    private class ManualMainHarness(hoverDelayMs: Long = 5L, hoverHoldMs: Long = 5L) {
        val exec = FakeExecutor()
        @Volatile var active = true
        val logs = mutableListOf<String>()
        private val lock = Object()
        private val queue = ArrayDeque<() -> Unit>()
        private val job = SupervisorJob()
        val scope = CoroutineScope(job + Dispatchers.Default)

        val controller = DexTouchController(
            executor = exec,
            scope = scope,
            post = { block ->
                synchronized(lock) {
                    queue.addLast(block)
                    (lock as Object).notifyAll()
                }
            },
            isTargetActive = { active },
            scheduleLongPress = {},
            cancelLongPress = {},
            log = { logs += it },
            hoverDelayMs = hoverDelayMs,
            hoverHoldMs = hoverHoldMs,
        )

        /** 模拟主线程消息队列：把一个任务排到队尾（例如新的触摸帧）。 */
        fun enqueue(block: () -> Unit) {
            synchronized(lock) { queue.addLast(block) }
        }

        fun awaitPending(timeoutMs: Long = 5000L) {
            synchronized(lock) {
                val deadline = System.currentTimeMillis() + timeoutMs
                while (queue.isEmpty()) {
                    val remain = deadline - System.currentTimeMillis()
                    if (remain <= 0) throw AssertionError("等待主线程任务超时 calls=${exec.calls} logs=$logs")
                    (lock as Object).wait(remain)
                }
            }
        }

        /** 主线程执行队首的一个任务。 */
        fun runNext() {
            val next = synchronized(lock) { queue.removeFirstOrNull() }
                ?: throw AssertionError("主线程队列为空 calls=${exec.calls}")
            next()
        }

        /** 模拟 CarUiCaster.retire()：在生命周期锁内置位退役标记，再把 reset 投递到主线程。 */
        fun retireOnCurrentThread() {
            controller.markRetired { active = false }
            enqueue { controller.reset() }
        }

        fun dispose() {
            job.cancel()
        }
    }

    /** 推进到「hover 已发出、最终校验任务正在主线程排队」的状态。 */
    private fun ManualMainHarness.advanceToFinalBlockQueued() {
        controller.onFrame(70, down(300, 400, 1000, desktop = true), "D0")
        controller.onLongPressTimer()
        awaitPending()
        runNext() // 第一个主线程任务：校验 + hover
        assertEquals(listOf("hover 300,400 ok=true"), exec.calls)
        awaitPending() // 第二个主线程任务：最终校验 + 注入 + 消费结果，已在队列里等待执行
    }

    @Test
    fun `并发边界 最终主线程任务执行前出现新手势 旧手势不注入右键`() {
        val h = ManualMainHarness()
        try {
            h.advanceToFinalBlockQueued()

            // 最终任务还在主线程队列里，新手势 DOWN 先被主线程处理
            h.controller.onFrame(70, down(500, 600, 1400, desktop = true), "D1")
            h.runNext() // 旧手势的最终任务：校验失败，不注入按键

            assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)
            assertTrue(h.logs.any { it.contains("等待期间已过期") })

            // 新手势本身正常：长按仍能弹出右键
            h.controller.onLongPressTimer()
            h.awaitPending(); h.runNext()
            h.awaitPending(); h.runNext()
            assertEquals(
                listOf("hover 300,400 ok=true", "hover 500,600 ok=true", "button 500,600 ok=true"),
                h.exec.calls,
            )
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `并发边界 最终主线程任务执行前松手 右键仍完成注入`() {
        val h = ManualMainHarness()
        try {
            h.advanceToFinalBlockQueued()
            h.controller.onFrame(70, up(300, 400, 1300, desktop = true), "U0")
            h.runNext()
            assertEquals(listOf("hover 300,400 ok=true", "button 300,400 ok=true"), h.exec.calls)
            assertTrue(h.logs.any { it.contains("secondaryClick display=70 OK") })
            assertTrue(h.exec.calls.none { it.startsWith("touch") })
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `并发边界 最终主线程任务执行前多指按下 旧手势不注入右键`() {
        val h = ManualMainHarness()
        try {
            h.advanceToFinalBlockQueued()
            h.controller.onFrame(70, pointerDown(320, 420, 1300, desktop = true), "P0")
            h.runNext()
            assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)
            assertTrue(h.logs.any { it.contains("等待期间已过期") })
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `并发边界 最终主线程任务执行前移动超阈值 旧手势不注入右键`() {
        val h = ManualMainHarness()
        try {
            h.advanceToFinalBlockQueued()
            h.controller.onFrame(70, move(380, 400, 1300, desktop = true), "M0")
            h.runNext()
            assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)
            assertTrue(h.logs.any { it.contains("等待期间已过期") })
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `并发边界 退役标志置位而主线程reset尚未执行 最终任务也不注入右键`() {
        val h = ManualMainHarness()
        try {
            h.advanceToFinalBlockQueued()
            // retire() 在别的线程发生：生命周期锁内置位退役标记，投递到主线程的 reset 还排在最终任务后面
            h.retireOnCurrentThread()
            h.runNext() // 最终任务：isTargetActive=false，拒绝注入
            h.runNext() // 之后才执行 reset
            assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)
            assertTrue(h.logs.any { it.contains("等待期间已过期") })
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `并发竞争 最终任务持锁注入期间 retire 线程等待 退役标记在注入完成后才置位`() {
        val h = ManualMainHarness()
        try {
            h.advanceToFinalBlockQueued()
            val retireStarted = CountDownLatch(1)
            val retireFinished = CountDownLatch(1)
            h.exec.onButton = {
                h.exec.onButton = null
                // 注入进行中（主线程任务正持有生命周期锁），另一个线程调用 retire
                thread {
                    retireStarted.countDown()
                    h.controller.markRetired { h.active = false }
                    retireFinished.countDown()
                }
                assertTrue(retireStarted.await(2, TimeUnit.SECONDS))
                // 注入尚未返回：retire 只能在锁外等待，退役标记还没有置位
                assertTrue(h.active)
                assertFalse(retireFinished.await(200, TimeUnit.MILLISECONDS))
            }

            h.runNext() // 最终任务：校验 + 注入 + 消费结果，全程持锁
            assertEquals(listOf("hover 300,400 ok=true", "button 300,400 ok=true"), h.exec.calls)
            assertTrue(h.logs.any { it.contains("secondaryClick display=70 OK") })
            // 注入完整结束后 retire 才拿到锁完成退役
            assertTrue(retireFinished.await(2, TimeUnit.SECONDS))
            assertFalse(h.active)
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `并发竞争 retire 先取得锁时 最终任务等待退役完成后校验失败不注入右键`() {
        val h = ManualMainHarness()
        try {
            h.advanceToFinalBlockQueued()
            val lockHeld = CountDownLatch(1)
            val releaseRetire = CountDownLatch(1)
            val retireFinished = CountDownLatch(1)
            thread {
                h.controller.markRetired {
                    lockHeld.countDown()
                    releaseRetire.await(2, TimeUnit.SECONDS)
                    h.active = false
                }
                retireFinished.countDown()
            }
            assertTrue(lockHeld.await(2, TimeUnit.SECONDS))

            // 主线程执行最终任务：会阻塞在生命周期锁上，直到 retire 释放
            val taskFinished = CountDownLatch(1)
            thread {
                h.runNext()
                taskFinished.countDown()
            }
            assertFalse(taskFinished.await(200, TimeUnit.MILLISECONDS))
            releaseRetire.countDown()

            assertTrue(taskFinished.await(2, TimeUnit.SECONDS))
            assertTrue(retireFinished.await(2, TimeUnit.SECONDS))
            assertFalse(h.active)
            assertEquals(listOf("hover 300,400 ok=true"), h.exec.calls)
            assertTrue(h.logs.any { it.contains("等待期间已过期") })
        } finally {
            h.dispose()
        }
    }

    @Test
    fun `并发边界 最终任务先于新手势执行时 校验注入消费在同一任务内完成`() {
        val h = ManualMainHarness()
        try {
            h.advanceToFinalBlockQueued()
            // 新手势帧队列排在最终任务后面（主线程先到先处理）
            h.enqueue { h.controller.onFrame(70, down(500, 600, 1400, desktop = true), "D1") }

            h.runNext() // 最终任务：此时旧手势仍有效 → 校验、注入、消费结果一气呵成
            assertEquals(listOf("hover 300,400 ok=true", "button 300,400 ok=true"), h.exec.calls)
            // 结果在同一任务内已被接受（不是“结果已过期”），手势状态已消费
            assertTrue(h.logs.any { it.contains("secondaryClick display=70 OK") })
            assertTrue(h.logs.none { it.contains("结果已过期") })
            // 结果已被消费：这次长按不再“当前有效”，不会重复注入
            assertFalse(h.controller.isLongPressCurrent(1L))

            h.runNext() // 之后才处理新手势 DOWN
            h.controller.onLongPressTimer()
            h.awaitPending(); h.runNext()
            h.awaitPending(); h.runNext()
            assertEquals(
                listOf("hover 300,400 ok=true", "button 300,400 ok=true", "hover 500,600 ok=true", "button 500,600 ok=true"),
                h.exec.calls,
            )
        } finally {
            h.dispose()
        }
    }
}
