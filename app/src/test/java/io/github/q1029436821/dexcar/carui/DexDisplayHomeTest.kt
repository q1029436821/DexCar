package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DexDisplayHomeTest {
    private fun top(pkg: String?, activity: String?) = DexWindowControl.TopTask(pkg, 1, activity)

    @Test
    fun `launcher SecondaryLauncher 判定为 DeX 桌面`() {
        assertTrue(
            DexDisplay.isHomeTask(
                top(
                    "com.sec.android.app.launcher",
                    "com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher",
                ),
            ),
        )
    }

    @Test
    fun `RecentsActivity 同包名不能当成桌面已就绪`() {
        assertFalse(
            DexDisplay.isHomeTask(
                top(
                    "com.sec.android.app.launcher",
                    "com.sec.android.app.launcher/com.android.launcher3.taskbar.RecentsActivity",
                ),
            ),
        )
    }

    @Test
    fun `空包名空 activity 不崩溃且不算桌面`() {
        assertFalse(DexDisplay.isHomeTask(top(null, null)))
        assertFalse(DexDisplay.isHomeTask(top(null, "com.x/.SecondaryLauncher")))
        assertFalse(DexDisplay.isHomeTask(top("com.tencent.mm", null)))
        // launcher 包名本身即视为桌面（activity 字段缺失时仍按包名判断）
        assertTrue(DexDisplay.isHomeTask(top("com.sec.android.app.launcher", null)))
        assertFalse(DexDisplay.isHomeTask(top("", "")))
    }

    @Test
    fun `普通应用任务不算桌面`() {
        assertFalse(DexDisplay.isHomeTask(top("com.tencent.mm", "com.tencent.mm/.ui.LauncherUI")))
        assertFalse(DexDisplay.isHomeTask(top("com.baidu.BaiduMap", "com.baidu.BaiduMap/com.baidu.navi.BaiduMap")))
    }

    @Test
    fun `dexservice 标记即使包名不同也判定为桌面`() {
        assertTrue(DexDisplay.isHomeTask(top("com.sec.android.app.launcher", "com.samsung.android.dexservice.Home")))
    }
}