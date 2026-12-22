package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.shizuku.ExecResult
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CarVoiceAssistantTest {
    @Test
    fun `bixby voice command targets the visible car display`() {
        val command = CarVoiceAssistant.bixbyStartCommand(10)
        assertTrue(command.startsWith("am start --display 10 "))
        assertTrue(command.contains(CarVoiceAssistant.BIXBY_VOICE_COMPONENT))
        assertTrue(command.contains("android.intent.action.VOICE_COMMAND"))
    }

    @Test
    fun `invalid display falls back to primary display`() {
        assertTrue(CarVoiceAssistant.bixbyStartCommand(-1).startsWith("am start --display 0 "))
        assertTrue(CarVoiceAssistant.fallbackAssistCommand(-1) == "input -d 0 keyevent 231")
    }

    @Test
    fun `fallback assistant request is sent to the car display`() {
        val command = CarVoiceAssistant.fallbackAssistCommand(7)
        assertTrue(command.contains("-d 7"))
        assertTrue(command.contains("keyevent 231"))
    }

    @Test
    fun `bixby launch rejection detects am exception without relying on exit code`() {
        assertTrue(
            CarVoiceAssistant.bixbyRejected(
                ExecResult(0, "", "java.lang.SecurityException: Permission Denial: starting Intent"),
            ),
        )
        assertTrue(CarVoiceAssistant.bixbyRejected(ExecResult(1, "", "Error: Activity class does not exist")))
        assertFalse(
            CarVoiceAssistant.bixbyRejected(
                ExecResult(0, "Starting: Intent { act=android.intent.action.VOICE_COMMAND }", ""),
            ),
        )
    }
}
