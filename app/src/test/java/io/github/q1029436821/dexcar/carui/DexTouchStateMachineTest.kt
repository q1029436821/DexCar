package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Action
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Event
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_CANCEL
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_DOWN
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_MOVE
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_POINTER_DOWN
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_POINTER_UP
import io.github.q1029436821.dexcar.carui.DexTouchStateMachine.Companion.ACTION_UP
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DexTouchStateMachineTest {

    private fun down(x: Int, y: Int, t: Long, desktop: Boolean = false, taskbar: Boolean = false, overlay: Boolean = false, pointers: Int = 1) =
        Event(ACTION_DOWN, pointers, x, y, t, desktop, taskbar, overlay)

    private fun move(x: Int, y: Int, t: Long, desktop: Boolean = false, taskbar: Boolean = false, pointers: Int = 1) =
        Event(ACTION_MOVE, pointers, x, y, t, desktop, taskbar)

    private fun up(x: Int, y: Int, t: Long, desktop: Boolean = false, taskbar: Boolean = false) =
        Event(ACTION_UP, 1, x, y, t, desktop, taskbar)

    private fun cancel(t: Long, desktop: Boolean = false, taskbar: Boolean = false) =
        Event(ACTION_CANCEL, 1, 0, 0, t, desktop, taskbar)

    private fun pointerDown(x: Int, y: Int, t: Long, desktop: Boolean = false, taskbar: Boolean = false) =
        Event(ACTION_POINTER_DOWN, 2, x, y, t, desktop, taskbar)

    private fun pointerUp(x: Int, y: Int, t: Long, desktop: Boolean = false, taskbar: Boolean = false) =
        Event(ACTION_POINTER_UP, 2, x, y, t, desktop, taskbar)

    private fun longPress(m: DexTouchStateMachine): Action.LongPress? =
        m.onLongPressTimer().filterIsInstance<Action.LongPress>().firstOrNull()

    /**
     * 原生事件序列完整性不变量：任何 Pass 到系统的 MOVE/UP/CANCEL 都必须有对应的起始 DOWN
     * （Pass 的 DOWN 或 SyntheticDown），序列结束时系统侧手势必须已闭合。
     */
    private fun checkInvariant(m: DexTouchStateMachine, events: List<Event>): List<Action> {
        var active = false
        val all = mutableListOf<Action>()
        for (e in events) {
            for (a in m.onFrame(e)) {
                all += a
                when (a) {
                    Action.Pass -> when (e.action) {
                        ACTION_DOWN -> {
                            assertTrue("Pass DOWN while system gesture active", !active)
                            active = true
                        }
                        ACTION_UP, ACTION_CANCEL -> {
                            assertTrue("orphan Pass ${e.action} without DOWN", active)
                            active = false
                        }
                        else -> assertTrue("orphan Pass pointer/move without DOWN", active)
                    }
                    is Action.SyntheticDown -> {
                        assertTrue("SyntheticDown while system gesture active", !active)
                        active = true
                    }
                    else -> Unit
                }
            }
        }
        assertTrue("system touch left open at end of sequence", !active)
        return all
    }

    @Test
    fun `应用区单击原样下发`() {
        val m = DexTouchStateMachine()
        assertEquals(listOf(Action.CancelLongPress, Action.Pass), m.onFrame(down(100, 200, 1000)))
        assertEquals(1000L, m.downTime)
        assertEquals(listOf(Action.Pass), m.onFrame(move(101, 201, 1050)))
        assertEquals(listOf(Action.CancelLongPress, Action.Pass), m.onFrame(up(102, 202, 1100)))
        assertEquals(1000L, m.downTime)
    }

    @Test
    fun `桌面单击吞掉原生事件只发一次左键`() {
        val m = DexTouchStateMachine()
        assertEquals(listOf(Action.CancelLongPress, Action.ScheduleLongPress), m.onFrame(down(300, 400, 1000, desktop = true)))
        assertEquals(listOf(Action.CancelLongPress, Action.MouseClick(300, 400, false)), m.onFrame(up(300, 400, 1100, desktop = true)))
    }

    @Test
    fun `350ms 同位置的第二次点击标记为双击第二下`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        m.onFrame(up(300, 400, 1100, desktop = true))
        m.onFrame(down(310, 405, 1200, desktop = true))
        val out = m.onFrame(up(310, 405, 1300, desktop = true))
        assertEquals(listOf(Action.CancelLongPress, Action.MouseClick(310, 405, true)), out)
        // 双击后重新计时：第三下是新的单击
        m.onFrame(down(310, 405, 1350, desktop = true))
        assertEquals(listOf(Action.CancelLongPress, Action.MouseClick(310, 405, false)), m.onFrame(up(310, 405, 1400, desktop = true)))
    }

    @Test
    fun `超过双击间隔或偏移过大不算双击`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        m.onFrame(up(300, 400, 1100, desktop = true))
        m.onFrame(down(300, 400, 1500, desktop = true))
        assertEquals(listOf(Action.CancelLongPress, Action.MouseClick(300, 400, false)), m.onFrame(up(300, 400, 1600, desktop = true)))

        val m2 = DexTouchStateMachine()
        m2.onFrame(down(300, 400, 1000, desktop = true))
        m2.onFrame(up(300, 400, 1100, desktop = true))
        m2.onFrame(down(350, 400, 1200, desktop = true))
        assertEquals(listOf(Action.CancelLongPress, Action.MouseClick(350, 400, false)), m2.onFrame(up(350, 400, 1300, desktop = true)))
    }

    @Test
    fun `桌面长按触发右键且松手不再补事件`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val g = m.gestureId
        assertEquals(Action.LongPress(g, 300, 400), longPress(m))
        // 定时器再次触发无效
        assertTrue(m.onLongPressTimer().isEmpty())
        assertTrue(m.onSecondaryResult(g, true))
        // 长按已触发：手势进行中的 MOVE 不再下发原生事件
        assertTrue(m.onFrame(move(310, 410, 1200, desktop = true)).none { it == Action.Pass })
        // 已经取消过，UP 不再下发
        assertEquals(listOf(Action.CancelLongPress), m.onFrame(up(300, 400, 1700, desktop = true)))
    }

    @Test
    fun `右键失败时消费剩余事件不发送孤立 UP`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val g = m.gestureId
        val lp = longPress(m)!!
        assertTrue(m.onSecondaryResult(lp.gestureId, false)) // 结果已应用到当前手势
        // 桌面没有原生 DOWN：右键失败后 UP/CANCEL/MOVE 全部吞掉，不能发孤立事件
        val out = m.onFrame(up(300, 400, 1700, desktop = true))
        assertEquals(listOf(Action.CancelLongPress), out)
        assertTrue(out.none { it == Action.Pass })
        assertEquals(g, m.gestureId)
    }

    @Test
    fun `桌面拖动补发 DOWN 并继续下发 MOVE`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val out = m.onFrame(move(340, 400, 1100, desktop = true))
        assertEquals(listOf(Action.CancelLongPress, Action.SyntheticDown(300, 400), Action.Pass), out)
        // 拖动之后不再是点击
        val upOut = m.onFrame(up(340, 400, 1200, desktop = true))
        assertEquals(listOf(Action.CancelLongPress, Action.Pass), upOut)
        assertTrue(upOut.none { it is Action.MouseClick })
    }

    @Test
    fun `桌面小范围抖动不发放无对应 DOWN 的 MOVE 仍算点击`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        // 起始 DOWN 被吞掉，MOVE 也不能单独下发
        assertEquals(emptyList<Action>(), m.onFrame(move(310, 410, 1050, desktop = true)))
        assertEquals(listOf(Action.CancelLongPress, Action.MouseClick(310, 410, false)), m.onFrame(up(310, 410, 1100, desktop = true)))
    }

    @Test
    fun `桌面 ACTION_CANCEL 不发放无对应 DOWN 的 CANCEL`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val out = m.onFrame(cancel(1050, desktop = true))
        assertEquals(listOf(Action.CancelLongPress), out)
        assertTrue(out.none { it == Action.Pass })
        // 取消后状态清零
        assertTrue(m.onLongPressTimer().isEmpty())
        assertEquals(listOf(Action.CancelLongPress, Action.ScheduleLongPress), m.onFrame(down(10, 10, 2000, desktop = true)))
    }

    @Test
    fun `任务栏单击走 TaskbarTap 且不补原生事件`() {
        val m = DexTouchStateMachine()
        assertEquals(listOf(Action.CancelLongPress), m.onFrame(down(50, 700, 1000, taskbar = true)))
        val out = m.onFrame(up(50, 700, 1100, taskbar = true))
        assertEquals(listOf(Action.CancelLongPress, Action.TaskbarTap(50, 700)), out)
        assertTrue(out.none { it == Action.Pass })
    }

    @Test
    fun `任务栏拖动补发 DOWN 不再触发 TaskbarTap`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(50, 700, 1000, taskbar = true))
        assertEquals(
            listOf(Action.CancelLongPress, Action.SyntheticDown(50, 700), Action.Pass),
            m.onFrame(move(50, 600, 1100, taskbar = true)),
        )
        assertEquals(listOf(Action.CancelLongPress, Action.Pass), m.onFrame(up(50, 600, 1200, taskbar = true)))
    }

    @Test
    fun `任务栏长按不触发右键`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(50, 700, 1000, taskbar = true))
        assertTrue(m.onLongPressTimer().isEmpty())
    }

    @Test
    fun `任务栏上取消不产生点击`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(50, 700, 1000, taskbar = true))
        assertEquals(listOf(Action.CancelLongPress), m.onFrame(cancel(1100, taskbar = true)))
    }

    @Test
    fun `多指按下取消长按资格`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val out = m.onFrame(pointerDown(320, 420, 1100, desktop = true))
        assertEquals(listOf(Action.CancelLongPress), out)
        assertTrue(m.onLongPressTimer().isEmpty())
    }

    @Test
    fun `桌面多指完整序列最终 UP 不产生单击`() {
        val m = DexTouchStateMachine()
        val all = mutableListOf<Action>()
        all += m.onFrame(down(300, 400, 1000, desktop = true))
        all += m.onFrame(pointerDown(320, 420, 1100, desktop = true))
        all += m.onFrame(pointerUp(320, 420, 1150, desktop = true))
        all += m.onFrame(up(300, 400, 1200, desktop = true))
        assertTrue(all.none { it is Action.MouseClick })
        assertTrue(all.none { it == Action.Pass })
        assertTrue(m.onLongPressTimer().isEmpty())
    }

    @Test
    fun `任务栏多指完整序列不产生 TaskbarTap`() {
        val m = DexTouchStateMachine()
        val all = mutableListOf<Action>()
        all += m.onFrame(down(50, 700, 1000, taskbar = true))
        all += m.onFrame(pointerDown(80, 690, 1100, taskbar = true))
        all += m.onFrame(pointerUp(80, 690, 1150, taskbar = true))
        all += m.onFrame(up(50, 700, 1200, taskbar = true))
        assertTrue(all.none { it is Action.TaskbarTap })
        assertTrue(all.none { it == Action.Pass })
    }

    @Test
    fun `多指后 MOVE 不产生孤立事件`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        m.onFrame(pointerDown(320, 420, 1100, desktop = true))
        val out = m.onFrame(move(600, 400, 1150, desktop = true, pointers = 2))
        assertTrue(out.none { it == Action.Pass })
        assertTrue(out.none { it is Action.SyntheticDown })
    }

    @Test
    fun `应用区多指照常下发`() {
        val m = DexTouchStateMachine()
        assertEquals(listOf(Action.CancelLongPress, Action.Pass), m.onFrame(down(100, 200, 1000)))
        assertEquals(listOf(Action.CancelLongPress, Action.Pass), m.onFrame(pointerDown(120, 220, 1050)))
        assertEquals(listOf(Action.CancelLongPress, Action.Pass), m.onFrame(pointerUp(120, 220, 1100)))
        assertEquals(listOf(Action.CancelLongPress, Action.Pass), m.onFrame(up(100, 200, 1150)))
        assertTrue(m.onLongPressTimer().isEmpty())
    }

    @Test
    fun `悬浮控制条区域不触发长按`() {
        val m = DexTouchStateMachine()
        assertEquals(listOf(Action.CancelLongPress), m.onFrame(down(300, 400, 1000, desktop = true, overlay = true)))
        assertTrue(m.onLongPressTimer().isEmpty())
    }

    @Test
    fun `每次 DOWN 更新 downTime 并沿用到 UP`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(100, 200, 1000))
        m.onFrame(up(100, 200, 1100))
        assertEquals(1000L, m.downTime)
        m.onFrame(down(100, 200, 2500))
        assertEquals(2500L, m.downTime)
        m.onFrame(move(110, 210, 2550))
        assertEquals(2500L, m.downTime)
        m.onFrame(up(110, 210, 2600))
        assertEquals(2500L, m.downTime)
    }

    @Test
    fun `桌面按下超过 700ms 才松手不再当点击也不发孤立 UP`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        // 定时器没有触发（例如被取消）但松手超过 700ms
        val out = m.onFrame(up(300, 400, 1800, desktop = true))
        assertEquals(listOf(Action.CancelLongPress), out)
    }

    @Test
    fun `550ms 后立即松手 已触发的右键仍待注入且只消费一次`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val lp = longPress(m)!!
        assertTrue(m.isLongPressCurrent(lp.gestureId))
        // 定时器触发后 25ms 内用户松手：干净抬手不补任何事件，但已触发的右键仍可完成
        assertEquals(listOf(Action.CancelLongPress), m.onFrame(up(300, 400, 1555, desktop = true)))
        assertTrue(m.isLongPressCurrent(lp.gestureId))
        // 右键注入完成后消费掉这次长按，重复回传不能再改状态
        assertTrue(m.onSecondaryResult(lp.gestureId, true))
        assertFalse(m.isLongPressCurrent(lp.gestureId))
        assertFalse(m.onSecondaryResult(lp.gestureId, true))
        // 下一次手势不受影响
        m.onFrame(down(100, 200, 2000, desktop = true))
        assertEquals(listOf(Action.CancelLongPress, Action.MouseClick(100, 200, false)), m.onFrame(up(100, 200, 2100, desktop = true)))
    }

    @Test
    fun `抬手后新手势 DOWN 让旧右键请求失效`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val lp = longPress(m)!!
        m.onFrame(up(300, 400, 1555, desktop = true))
        assertTrue(m.isLongPressCurrent(lp.gestureId))
        // 新手势开始：旧手势的右键立即过期
        m.onFrame(down(500, 500, 1600, desktop = true))
        assertFalse(m.isLongPressCurrent(lp.gestureId))
        assertFalse(m.onSecondaryResult(lp.gestureId, true))
        // 新手势正常单击
        assertEquals(listOf(Action.CancelLongPress, Action.MouseClick(500, 500, false)), m.onFrame(up(500, 500, 1650, desktop = true)))
    }

    @Test
    fun `抬手后多指按下或 CANCEL 让旧右键请求失效`() {
        val multi = DexTouchStateMachine()
        multi.onFrame(down(300, 400, 1000, desktop = true))
        val lp1 = longPress(multi)!!
        multi.onFrame(up(300, 400, 1555, desktop = true))
        assertTrue(multi.isLongPressCurrent(lp1.gestureId))
        multi.onFrame(pointerDown(320, 420, 1600, desktop = true))
        assertFalse(multi.isLongPressCurrent(lp1.gestureId))
        assertFalse(multi.onSecondaryResult(lp1.gestureId, true))

        val cancel = DexTouchStateMachine()
        cancel.onFrame(down(300, 400, 1000, desktop = true))
        val lp2 = longPress(cancel)!!
        cancel.onFrame(up(300, 400, 1555, desktop = true))
        assertTrue(cancel.isLongPressCurrent(lp2.gestureId))
        cancel.onFrame(cancel(1600, desktop = true))
        assertFalse(cancel.isLongPressCurrent(lp2.gestureId))
        assertFalse(cancel.onSecondaryResult(lp2.gestureId, true))
    }

    @Test
    fun `普通单击的抬手不会留下待注入右键`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val g = m.gestureId
        m.onFrame(up(300, 400, 1100, desktop = true))
        assertFalse(m.isLongPressCurrent(g))
        assertFalse(m.onSecondaryResult(g, true))
    }

    @Test
    fun `旧手势回调遇到新手势不得修改新手势状态`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val old = longPress(m)!!
        m.onFrame(up(300, 400, 1600, desktop = true))

        // 新手势开始
        m.onFrame(down(500, 300, 2000, desktop = true))
        val fresh = m.gestureId
        assertTrue(fresh != old.gestureId)
        // 旧手势的右键成功了才回来
        assertFalse(m.onSecondaryResult(old.gestureId, true))
        assertTrue(m.isLongPressCurrent(fresh) == false) // 新手势还没触发长按
        // 新手势正常单击，不受旧回调影响
        assertEquals(listOf(Action.CancelLongPress, Action.MouseClick(500, 300, false)), m.onFrame(up(500, 300, 2100, desktop = true)))
    }

    @Test
    fun `Listener 退役后旧长按回调不生效`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val lp = longPress(m)!!
        m.reset()
        assertFalse(m.isLongPressCurrent(lp.gestureId))
        assertFalse(m.onSecondaryResult(lp.gestureId, true))
        assertTrue(m.onLongPressTimer().isEmpty())
    }

    @Test
    fun `原生事件序列完整性不变量`() {
        // 应用区单击
        checkInvariant(DexTouchStateMachine(), listOf(down(100, 200, 1000), move(101, 201, 1050), up(102, 202, 1100)))
        // 桌面单击
        checkInvariant(DexTouchStateMachine(), listOf(down(300, 400, 1000, desktop = true), up(300, 400, 1100, desktop = true)))
        // 桌面双击
        checkInvariant(
            DexTouchStateMachine(),
            listOf(
                down(300, 400, 1000, desktop = true), up(300, 400, 1100, desktop = true),
                down(300, 400, 1200, desktop = true), up(300, 400, 1300, desktop = true),
            ),
        )
        // 桌面拖动（补发 SyntheticDown 后转原生）
        checkInvariant(
            DexTouchStateMachine(),
            listOf(
                down(300, 400, 1000, desktop = true),
                move(340, 400, 1100, desktop = true),
                move(360, 400, 1150, desktop = true),
                up(360, 400, 1200, desktop = true),
            ),
        )
        // 任务栏单击 / 拖动
        checkInvariant(DexTouchStateMachine(), listOf(down(50, 700, 1000, taskbar = true), up(50, 700, 1100, taskbar = true)))
        checkInvariant(
            DexTouchStateMachine(),
            listOf(down(50, 700, 1000, taskbar = true), move(50, 600, 1100, taskbar = true), up(50, 600, 1200, taskbar = true)),
        )
        // 多指
        checkInvariant(
            DexTouchStateMachine(),
            listOf(
                down(300, 400, 1000, desktop = true),
                pointerDown(320, 420, 1100, desktop = true),
                move(330, 430, 1120, desktop = true, pointers = 2),
                pointerUp(320, 420, 1150, desktop = true),
                up(300, 400, 1200, desktop = true),
            ),
        )
        checkInvariant(
            DexTouchStateMachine(),
            listOf(
                down(100, 200, 1000), pointerDown(120, 220, 1050), move(130, 230, 1070, pointers = 2),
                pointerUp(120, 220, 1100), up(100, 200, 1150),
            ),
        )
        // 桌面取消 / 任务栏取消
        checkInvariant(DexTouchStateMachine(), listOf(down(300, 400, 1000, desktop = true), cancel(1050, desktop = true)))
        checkInvariant(DexTouchStateMachine(), listOf(down(50, 700, 1000, taskbar = true), cancel(1050, taskbar = true)))
    }

    @Test
    fun `长按成功与失败序列都不产生孤立事件`() {
        // 成功：右键 + cancel 已注入，UP 吞掉
        val ok = DexTouchStateMachine()
        val okEvents = mutableListOf<Action>()
        okEvents += ok.onFrame(down(300, 400, 1000, desktop = true))
        val lp = longPress(ok)!!
        assertTrue(ok.onSecondaryResult(lp.gestureId, true))
        okEvents += ok.onFrame(up(300, 400, 1600, desktop = true))
        assertTrue(okEvents.none { it == Action.Pass })
        assertFalse(ok.gestureActive)

        // 失败：整个手势吞掉
        val fail = DexTouchStateMachine()
        val failEvents = mutableListOf<Action>()
        failEvents += fail.onFrame(down(300, 400, 1000, desktop = true))
        val lp2 = longPress(fail)!!
        fail.onSecondaryResult(lp2.gestureId, false)
        failEvents += fail.onFrame(up(300, 400, 1600, desktop = true))
        assertTrue(failEvents.none { it == Action.Pass })
        assertFalse(fail.gestureActive)
    }
    @Test
    fun `长按触发后第二指按下使待执行右键失效`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val lp = longPress(m)!!
        assertTrue(m.isLongPressCurrent(lp.gestureId))
        val out = m.onFrame(pointerDown(320, 420, 1150, desktop = true))
        assertEquals(listOf(Action.CancelLongPress), out)
        assertFalse(m.isLongPressCurrent(lp.gestureId))
        assertFalse(m.onSecondaryResult(lp.gestureId, true))
        // 最终 UP 也不发送任何原生事件
        assertEquals(listOf(Action.CancelLongPress), m.onFrame(up(300, 400, 1200, desktop = true)))
    }

    @Test
    fun `长按触发后手指明显移动使待执行右键失效`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val lp = longPress(m)!!
        // 超过 24px 的移动
        m.onFrame(move(380, 400, 1150, desktop = true))
        assertFalse(m.isLongPressCurrent(lp.gestureId))
        assertFalse(m.onSecondaryResult(lp.gestureId, true))
    }

    @Test
    fun `长按触发后的小范围抖动仍保持有效`() {
        val m = DexTouchStateMachine()
        m.onFrame(down(300, 400, 1000, desktop = true))
        val lp = longPress(m)!!
        m.onFrame(move(310, 410, 1100, desktop = true))
        assertTrue(m.isLongPressCurrent(lp.gestureId))
        assertTrue(m.onSecondaryResult(lp.gestureId, true))
        // 结果回报后请求已结束，重复回报无效
        assertFalse(m.isLongPressCurrent(lp.gestureId))
        assertFalse(m.onSecondaryResult(lp.gestureId, true))
    }

    @Test
    fun `任务栏左下角多任务和主页区域按实测坐标识别`() {
        // 用户日志中的实际点击坐标
        assertEquals(DexTaskbarNav.RECENTS, dexTaskbarNavAt(30))
        assertEquals(DexTaskbarNav.RECENTS, dexTaskbarNavAt(38))
        assertEquals(DexTaskbarNav.RECENTS, dexTaskbarNavAt(53))
        assertEquals(DexTaskbarNav.HOME, dexTaskbarNavAt(79))
        assertEquals(DexTaskbarNav.HOME, dexTaskbarNavAt(103))
        assertEquals(DexTaskbarNav.HOME, dexTaskbarNavAt(127))
        // 返回键与任务栏其余区域不拦截
        assertEquals(DexTaskbarNav.BACK, dexTaskbarNavAt(128))
        assertEquals(DexTaskbarNav.BACK, dexTaskbarNavAt(153))
        assertEquals(DexTaskbarNav.BACK, dexTaskbarNavAt(180))
        assertNull(dexTaskbarNavAt(182))
        assertNull(dexTaskbarNavAt(985))
    }
}
