package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexTaskBinderTest {
    @Test
    fun buildCommand_installsHelperOnceThenCallsBinderCli() {
        val full = DexTaskBinder.buildCommand(1206, "QUJD")
        assertTrue(full.contains("printf %s 'QUJD' | base64 -d"))
        assertTrue(full.contains("/data/local/tmp/dexcar_task_helper_v1.dex"))
        assertTrue(full.contains("io.github.q1029436821.dexcar.helper.TaskBinderCli minimize 1206"))

        val short = DexTaskBinder.buildCommand(1206, null)
        assertFalse(short.contains("base64"))
        assertTrue(short.startsWith("CLASSPATH=/data/local/tmp/dexcar_task_helper_v1.dex app_process"))
    }

    @Test
    fun isSuccess_requiresExitZeroAndMinimizeTrue() {
        assertTrue(DexTaskBinder.isSuccess(0, "minimize=true"))
        assertFalse(DexTaskBinder.isSuccess(3, "minimize=false"))
        assertFalse(DexTaskBinder.isSuccess(0, "error=SecurityException"))
    }
}