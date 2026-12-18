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
    fun `解析横屏方向覆盖的包级状态`() {
        val dump = """
            ChangeId(174042936; name=FORCE_RESIZE_APP; disabled; overridable)
            ChangeId(265464455; name=OVERRIDE_ANY_ORIENTATION; disabled; packageOverrides={com.tencent.mm=true}; rawOverrides={com.tencent.mm=true}; overridable)
            ChangeId(310816437; name=OVERRIDE_ANY_ORIENTATION_TO_USER; disabled; packageOverrides={com.tencent.mm=false}; rawOverrides={com.tencent.mm=false}; overridable)
        """.trimIndent()
        assertEquals(
            DexCompat.OverrideState.ENABLED,
            DexCompat.parseOverrideState(dump, "com.tencent.mm", DexCompat.OVERRIDE_ANY_ORIENTATION_ID),
        )
        assertEquals(
            DexCompat.OverrideState.DISABLED,
            DexCompat.parseOverrideState(dump, "com.tencent.mm", DexCompat.OVERRIDE_ANY_ORIENTATION_TO_USER_ID),
        )
        assertEquals(
            DexCompat.OverrideState.DEFAULT,
            DexCompat.parseOverrideState(dump, "com.ss.android.ugc.aweme", DexCompat.OVERRIDE_ANY_ORIENTATION_ID),
        )
        assertEquals(
            DexCompat.OverrideState.DEFAULT,
            DexCompat.parseOverrideState(dump, "com.tencent.mm", DexCompat.FORCE_RESIZE_APP_ID),
        )
    }

    @Test
    fun `恢复日志兼容 v1 三列与 v2 四列并去重`() {
        val lines = listOf(
            "v1|com.tencent.mm|default",
            "v2|com.tencent.mm|enabled|${DexCompat.OVERRIDE_ANY_ORIENTATION_ID}",
            "v2|com.tencent.mm|default|${DexCompat.OVERRIDE_ANY_ORIENTATION_TO_USER_ID}",
            "v2|com.tencent.mm|default|999999",
            "v1|com.tencent.mm|default",
            "v2|com.bad.app|unknown|${DexCompat.FORCE_RESIZE_APP_ID}",
            "garbage",
        )
        val entries = DexCompat.parseJournalLines(lines)
        assertEquals(3, entries.size)
        assertEquals(DexCompat.FORCE_RESIZE_APP_ID, entries[0].changeId)
        assertEquals(DexCompat.OverrideState.DEFAULT, entries[0].original)
        assertEquals(DexCompat.OVERRIDE_ANY_ORIENTATION_ID, entries[1].changeId)
        assertEquals(DexCompat.OverrideState.ENABLED, entries[1].original)
        assertEquals(DexCompat.OVERRIDE_ANY_ORIENTATION_TO_USER_ID, entries[2].changeId)
        assertEquals(entries.map { it.changeId to it.packageName }.toSet().size, entries.size)
        // 序列化后可原样解析回来
        val round = DexCompat.parseJournalLines(entries.map { DexCompat.serializeEntry(it) })
        assertEquals(entries, round)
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
