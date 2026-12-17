package io.github.q1029436821.dexcar.spike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MouseHoverSequenceTest {

    @Test
    fun `首次定位发 ENTER 后 MOVE 两帧都成功并进入 hovering`() {
        val calls = mutableListOf<String>()
        val r = MouseHoverSequence.inject(
            alreadyHovering = false,
            sendEnter = { calls += "enter"; true },
            sendMove = { calls += "move"; true },
            sendExit = { calls += "exit"; true },
        )
        assertTrue(r.ok)
        assertTrue(r.hovering)
        assertEquals(listOf("enter", "move"), calls)
        assertEquals("enter=true,move=true", r.trace)
        assertEquals("OK", MouseHoverSequence.reply(r, ""))
    }

    @Test
    fun `未记录 hovering 但系统仍 hovering 时 ENTER 被拒后用 EXIT 复位并重试成功`() {
        val calls = mutableListOf<String>()
        var enterAttempts = 0
        val r = MouseHoverSequence.inject(
            alreadyHovering = false,
            sendEnter = {
                calls += "enter"
                enterAttempts++
                enterAttempts > 1
            },
            sendMove = { calls += "move"; true },
            sendExit = { calls += "exit"; true },
        )
        assertTrue(r.ok)
        assertTrue(r.hovering)
        assertEquals(listOf("enter", "exit", "enter", "move"), calls)
        assertEquals("enter=false,exit=true,enter=true,move=true", r.trace)
    }

    @Test
    fun `未记录 hovering 且 ENTER 始终失败时保持未 hovering`() {
        val calls = mutableListOf<String>()
        val r = MouseHoverSequence.inject(
            alreadyHovering = false,
            sendEnter = { calls += "enter"; false },
            sendMove = { calls += "move"; true },
            sendExit = { calls += "exit"; true },
        )
        assertFalse(r.ok)
        assertFalse(r.hovering)
        assertEquals(listOf("enter", "exit", "enter"), calls)
        assertEquals("enter=false,exit=true,enter=false", r.trace)
        val reply = MouseHoverSequence.reply(r, "inject 返回 false (display=75 action=ACTION_HOVER_ENTER)")
        assertEquals(
            "ERR inject 返回 false (display=75 action=ACTION_HOVER_ENTER) [hover enter=false,exit=true,enter=false]",
            reply,
        )
    }

    @Test
    fun `首次 ENTER 成功但 MOVE 失败返回失败且记住 hovering 为 true`() {
        val calls = mutableListOf<String>()
        val r = MouseHoverSequence.inject(
            alreadyHovering = false,
            sendEnter = { calls += "enter"; true },
            sendMove = { calls += "move"; false },
            sendExit = { calls += "exit"; true },
        )
        assertFalse(r.ok)
        assertTrue(r.hovering)
        assertEquals(listOf("enter", "move"), calls)
        assertTrue(MouseHoverSequence.reply(r, "inject 返回 false").startsWith("ERR "))
    }

    @Test
    fun `已 hovering 时只发 MOVE 不再重复 ENTER 也不再发 EXIT`() {
        val calls = mutableListOf<String>()
        val r = MouseHoverSequence.inject(
            alreadyHovering = true,
            sendEnter = { calls += "enter"; true },
            sendMove = { calls += "move"; true },
            sendExit = { calls += "exit"; true },
        )
        assertTrue(r.ok)
        assertTrue(r.hovering)
        assertEquals(listOf("move"), calls)
    }

    @Test
    fun `已 hovering 时 MOVE 失败先 EXIT 复位再重试 ENTER 和 MOVE 成功`() {
        val calls = mutableListOf<String>()
        var moveAttempts = 0
        val r = MouseHoverSequence.inject(
            alreadyHovering = true,
            sendEnter = { calls += "enter"; true },
            sendMove = {
                calls += "move"
                moveAttempts++
                moveAttempts > 1
            },
            sendExit = { calls += "exit"; true },
        )
        assertTrue(r.ok)
        assertTrue(r.hovering)
        assertEquals(listOf("move", "exit", "enter", "move"), calls)
    }

    @Test
    fun `已 hovering 时恢复重试的 ENTER 失败返回失败且标记未 hovering`() {
        val calls = mutableListOf<String>()
        val r = MouseHoverSequence.inject(
            alreadyHovering = true,
            sendEnter = { calls += "enter"; false },
            sendMove = { calls += "move"; false },
            sendExit = { calls += "exit"; false },
        )
        assertFalse(r.ok)
        assertFalse(r.hovering)
        assertEquals(listOf("move", "exit", "enter"), calls)
    }

    @Test
    fun `已 hovering 时恢复重试的 MOVE 再次失败返回失败但保持 hovering`() {
        val calls = mutableListOf<String>()
        val r = MouseHoverSequence.inject(
            alreadyHovering = true,
            sendEnter = { calls += "enter"; true },
            sendMove = { calls += "move"; false },
            sendExit = { calls += "exit"; true },
        )
        assertFalse(r.ok)
        assertTrue(r.hovering)
        assertEquals(listOf("move", "exit", "enter", "move"), calls)
    }

    @Test
    fun `首次 ENTER 注入抛异常按失败处理并尝试 EXIT 复位`() {
        val calls = mutableListOf<String>()
        val r = MouseHoverSequence.inject(
            alreadyHovering = false,
            sendEnter = { calls += "enter"; throw IllegalStateException("binder dead") },
            sendMove = { calls += "move"; true },
            sendExit = { calls += "exit"; true },
        )
        assertFalse(r.ok)
        assertFalse(r.hovering)
        assertEquals(listOf("enter", "exit", "enter"), calls)
    }

    @Test
    fun `首次 MOVE 注入抛异常按失败处理但保留 hovering`() {
        val r = MouseHoverSequence.inject(
            alreadyHovering = false,
            sendEnter = { true },
            sendMove = { throw IllegalStateException("binder dead") },
            sendExit = { true },
        )
        assertFalse(r.ok)
        assertTrue(r.hovering)
    }

    @Test
    fun `已 hovering 时 MOVE 抛异常走同样的 EXIT 复位恢复流程`() {
        val calls = mutableListOf<String>()
        var first = true
        val r = MouseHoverSequence.inject(
            alreadyHovering = true,
            sendEnter = { calls += "enter"; true },
            sendMove = {
                calls += "move"
                if (first) {
                    first = false
                    throw IllegalStateException("binder dead")
                }
                true
            },
            sendExit = { calls += "exit"; true },
        )
        assertTrue(r.ok)
        assertTrue(r.hovering)
        assertEquals(listOf("move", "exit", "enter", "move"), calls)
    }

    @Test
    fun `EXIT 复位本身抛异常不影响后续重试`() {
        val calls = mutableListOf<String>()
        var moveAttempts = 0
        val r = MouseHoverSequence.inject(
            alreadyHovering = true,
            sendEnter = { calls += "enter"; true },
            sendMove = {
                calls += "move"
                moveAttempts++
                moveAttempts > 1
            },
            sendExit = { calls += "exit"; throw IllegalStateException("binder dead") },
        )
        assertTrue(r.ok)
        assertTrue(r.hovering)
        assertEquals(listOf("move", "exit", "enter", "move"), calls)
    }

    @Test
    fun `失败但错误原因为空时给出默认原因`() {
        assertEquals("ERR mouse hover inject failed", MouseHoverSequence.reply(false, ""))
        assertEquals("ERR mouse hover inject failed", MouseHoverSequence.reply(false, "   "))
    }
}
