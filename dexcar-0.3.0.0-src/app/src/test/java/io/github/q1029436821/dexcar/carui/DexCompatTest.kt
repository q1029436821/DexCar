package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DexCompatTest {
    private val enabledLine =
        "ChangeId(174042936; name=FORCE_RESIZE_APP; disabled; " +
            "packageOverrides={com.baidu.BaiduMap=true}; rawOverrides={com.baidu.BaiduMap=true}; overridable)"

    @Test
    fun `解析已启用的包级覆盖`() {
        assertEquals(
            DexCompat.OverrideState.ENABLED,
            DexCompat.parseOverrideState(enabledLine, "com.baidu.BaiduMap"),
        )
    }

    @Test
    fun `解析显式禁用的包级覆盖`() {
        val line = "ChangeId(174042936; name=FORCE_RESIZE_APP; disabled; " +
            "packageOverrides={com.baidu.BaiduMap=false}; rawOverrides={com.baidu.BaiduMap=false}; overridable)"
        assertEquals(
            DexCompat.OverrideState.DISABLED,
            DexCompat.parseOverrideState(line, "com.baidu.BaiduMap"),
        )
    }

    @Test
    fun `没有包级覆盖视为默认`() {
        val empty = "ChangeId(174042936; name=FORCE_RESIZE_APP; disabled; overridable)"
        assertEquals(DexCompat.OverrideState.DEFAULT, DexCompat.parseOverrideState(empty, "com.baidu.BaiduMap"))
        val other = "ChangeId(174042936; name=FORCE_RESIZE_APP; disabled; " +
            "packageOverrides={com.other.app=true}; overridable)"
        assertEquals(DexCompat.OverrideState.DEFAULT, DexCompat.parseOverrideState(other, "com.baidu.BaiduMap"))
    }

    @Test
    fun `缺失 change 行时返回无法识别`() {
        assertNull(DexCompat.parseOverrideState("ChangeId(1; name=OTHER; disabled)", "com.baidu.BaiduMap"))
        assertNull(DexCompat.parseOverrideState("", "com.baidu.BaiduMap"))
    }

    @Test
    fun `installed package list parser ignores warnings and duplicate packages`() {
        val out = """
            package:com.baidu.BaiduMap
            package:com.tencent.mm
            warning: something
            package:com.tencent.mm
        """.trimIndent()
        assertEquals(setOf("com.baidu.BaiduMap", "com.tencent.mm"), DexCompat.parseInstalledPackages(out))
        assertEquals(emptySet<String>(), DexCompat.parseInstalledPackages(""))
    }
}
