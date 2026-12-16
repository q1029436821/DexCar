package io.github.q1029436821.dexcar.spike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MouseButtonSequenceTest {

    private class FakeInjector {
        val calls = mutableListOf<String>()
        val results = mutableMapOf<String, String?>(
            "down" to null,
            "press" to null,
            "release" to null,
            "up" to null,
        )
        var throwOn: String? = null

        private fun send(stage: String): String? {
            calls += stage
            if (throwOn == stage) throw IllegalStateException("binder dead at $stage")
            return results[stage]
        }

        fun run(): MouseButtonSequence.Outcome = MouseButtonSequence.run(
            sendDown = { send("down") },
            sendPress = { send("press") },
            sendRelease = { send("release") },
            sendUp = { send("up") },
        )
    }

    @Test
    fun `四阶段全部成功返回 OK 且按 DOWN PRESS RELEASE UP 顺序注入`() {
        val f = FakeInjector()
        val outcome = f.run()
        assertTrue(outcome.ok)
        assertNull(outcome.failedStage)
        assertTrue(outcome.upSent)
        assertTrue(outcome.upOk)
        assertEquals(listOf("down", "press", "release", "up"), f.calls)
        assertEquals("OK", MouseButtonSequence.reply(outcome))
    }

    @Test
    fun `DOWN 失败时后续阶段全部不注入 返回 DOWN 失败`() {
        val f = FakeInjector()
        f.results["down"] = "inject 返回 false (display=75)"
        val outcome = f.run()
        assertFalse(outcome.ok)
        assertEquals(MouseButtonSequence.Stage.DOWN, outcome.failedStage)
        assertFalse(outcome.upSent)
        assertEquals(listOf("down"), f.calls)
        assertEquals(
            "ERR button DOWN failed: inject 返回 false (display=75)",
            MouseButtonSequence.reply(outcome),
        )
    }

    @Test
    fun `PRESS 失败仍补发 RELEASE 与 UP 且报告 PRESS 失败`() {
        val f = FakeInjector()
        f.results["press"] = "setActionButton 失败: NoSuchMethodException: setActionButton"
        val outcome = f.run()
        assertFalse(outcome.ok)
        assertEquals(MouseButtonSequence.Stage.PRESS, outcome.failedStage)
        assertTrue(outcome.upSent)
        assertTrue(outcome.upOk)
        assertEquals(listOf("down", "press", "release", "up"), f.calls)
        assertEquals(
            "ERR button PRESS failed: setActionButton 失败: NoSuchMethodException: setActionButton",
            MouseButtonSequence.reply(outcome),
        )
    }

    @Test
    fun `RELEASE 失败仍补发 UP 且报告 RELEASE 失败`() {
        val f = FakeInjector()
        f.results["release"] = "inject 返回 false (display=75)"
        val outcome = f.run()
        assertFalse(outcome.ok)
        assertEquals(MouseButtonSequence.Stage.RELEASE, outcome.failedStage)
        assertTrue(outcome.upSent)
        assertTrue(outcome.upOk)
        assertEquals(listOf("down", "press", "release", "up"), f.calls)
        assertEquals(
            "ERR button RELEASE failed: inject 返回 false (display=75)",
            MouseButtonSequence.reply(outcome),
        )
    }

    @Test
    fun `UP 失败报告 UP 失败`() {
        val f = FakeInjector()
        f.results["up"] = "inject 返回 false (display=75)"
        val outcome = f.run()
        assertFalse(outcome.ok)
        assertEquals(MouseButtonSequence.Stage.UP, outcome.failedStage)
        assertTrue(outcome.upSent)
        assertFalse(outcome.upOk)
        assertEquals(listOf("down", "press", "release", "up"), f.calls)
        assertEquals("ERR button UP failed: inject 返回 false (display=75)", MouseButtonSequence.reply(outcome))
    }

    @Test
    fun `PRESS 抛异常按失败处理 仍补发 RELEASE 与 UP`() {
        val f = FakeInjector()
        f.throwOn = "press"
        val outcome = f.run()
        assertFalse(outcome.ok)
        assertEquals(MouseButtonSequence.Stage.PRESS, outcome.failedStage)
        assertTrue(outcome.upSent)
        assertEquals(listOf("down", "press", "release", "up"), f.calls)
    }

    @Test
    fun `UP 抛异常按失败处理并报告 UP 失败`() {
        val f = FakeInjector()
        f.throwOn = "up"
        val outcome = f.run()
        assertFalse(outcome.ok)
        assertEquals(MouseButtonSequence.Stage.UP, outcome.failedStage)
        assertFalse(outcome.upOk)
        assertEquals(listOf("down", "press", "release", "up"), f.calls)
    }

    @Test
    fun `多个阶段同时失败时报告第一个失败阶段及其自己的原因`() {
        val f = FakeInjector()
        f.results["press"] = "press 设置失败"
        f.results["release"] = "release 注入失败"
        f.results["up"] = "up 注入失败"
        val outcome = f.run()
        assertFalse(outcome.ok)
        assertEquals(MouseButtonSequence.Stage.PRESS, outcome.failedStage)
        assertEquals("press 设置失败", outcome.failedReason)
        assertFalse(outcome.upOk)
        assertEquals("ERR button PRESS failed: press 设置失败", MouseButtonSequence.reply(outcome))
        assertEquals(listOf("down", "press", "release", "up"), f.calls)
    }

    @Test
    fun `失败但错误原因为空时给出默认原因`() {
        val f = FakeInjector()
        f.results["release"] = ""
        val outcome = f.run()
        assertEquals("ERR button RELEASE failed: inject failed", MouseButtonSequence.reply(outcome))
    }

    @Test
    fun `actionButton 设置成功返回 null`() {
        val applied = mutableListOf<Int>()
        val error = MouseButtonSequence.configureActionButton(2) { applied += it }
        assertNull(error)
        assertEquals(listOf(2), applied)
    }

    @Test
    fun `actionButton 反射失败返回原因而不抛出`() {
        val error = MouseButtonSequence.configureActionButton(2) {
            throw NoSuchMethodException("setActionButton")
        }
        assertTrue(error != null && error.startsWith("setActionButton 失败: NoSuchMethodException"))
    }

    @Test
    fun `actionButton 设置失败计入对应按键阶段 仍继续 RELEASE 与 UP 清理`() {
        // 模拟生产路径：PRESS 的 actionButton 设置失败（事件不发送），序列仍执行 RELEASE 与 UP
        val calls = mutableListOf<String>()
        var pressSetupOk = false
        val outcome = MouseButtonSequence.run(
            sendDown = { calls += "down"; null },
            sendPress = {
                val setupError = MouseButtonSequence.configureActionButton(2) { throw IllegalAccessException("hidden") }
                if (setupError != null) {
                    calls += "press(setup-failed,not-sent)"
                    setupError
                } else {
                    calls += "press"; null
                }
            },
            sendRelease = { calls += "release"; null },
            sendUp = { calls += "up"; null },
        )
        assertFalse(outcome.ok)
        assertEquals(MouseButtonSequence.Stage.PRESS, outcome.failedStage)
        assertTrue(outcome.failedReason.contains("setActionButton 失败"))
        assertTrue(outcome.upSent)
        assertTrue(outcome.upOk)
        assertEquals(listOf("down", "press(setup-failed,not-sent)", "release", "up"), calls)
        assertFalse(pressSetupOk)
    }
}