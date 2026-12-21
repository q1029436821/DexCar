package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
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
            "v2|com.baidu.BaiduMap|default|${DexCompat.LEGACY_UNDEFINED_TO_NOSENSOR_ID}",
            "v2|com.tencent.mm|default|999999",
            "v1|com.tencent.mm|default",
            "v2|com.bad.app|unknown|${DexCompat.FORCE_RESIZE_APP_ID}",
            "garbage",
        )
        val entries = DexCompat.parseJournalLines(lines)
        assertEquals(4, entries.size)
        assertEquals(DexCompat.FORCE_RESIZE_APP_ID, entries[0].changeId)
        assertEquals(DexCompat.OverrideState.DEFAULT, entries[0].original)
        assertEquals(DexCompat.OVERRIDE_ANY_ORIENTATION_ID, entries[1].changeId)
        assertEquals(DexCompat.OverrideState.ENABLED, entries[1].original)
        assertEquals(DexCompat.OVERRIDE_ANY_ORIENTATION_TO_USER_ID, entries[2].changeId)
        assertEquals(DexCompat.LEGACY_UNDEFINED_TO_NOSENSOR_ID, entries[3].changeId)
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

    @Test
    fun `批量 compat 脚本按并发度分块并输出可解析标记`() {
        val targets = (1..5).map { DexCompat.CompatTarget(DexCompat.FORCE_RESIZE_APP_ID, "com.app$it") }
        val script = DexCompat.buildCompatBatchScript("enable", targets, parallelism = 2)
        // 5 个任务按并发度 2 分块：2+2+1 —— 3 次 wait，任务都后台执行并在结束时写 rc 文件
        assertEquals(3, Regex("(?m)^wait$").findAll(script).count())
        assertEquals(5, script.lines().count { it.endsWith(") &") })
        assertTrue(script.startsWith("D=/data/local/tmp/dexcar-compat-\$\$\n"))
        assertTrue(script.contains("mkdir -p \"\$D\" || exit 1"))
        assertTrue(
            script.contains(
                "( am compat enable 174042936 com.app1 >/dev/null 2>\"\$D/0.err\"; echo \$? > \"\$D/0.rc\" ) &",
            ),
        )
        assertTrue(script.contains("echo @@T:174042936:com.app5"))
        assertTrue(script.contains("echo @@RC:\$(cat \"\$D/4.rc\" 2>/dev/null || echo 99)"))
        assertTrue(script.contains("tr '\\n' ' '"))
        assertTrue(script.trimEnd().endsWith("rm -rf \"\$D\""))
        // 同一任务块内不超过并发度：第 1 块只含 app1/app2，不出现 app3
        val firstChunk = script.substringBefore("wait")
        assertTrue(firstChunk.contains("com.app1") && firstChunk.contains("com.app2"))
        assertFalse(firstChunk.contains("com.app3"))
        assertEquals("", DexCompat.buildCompatBatchScript("enable", emptyList()))
    }

    @Test
    fun `批量 compat 解析成功失败与各自错误信息`() {
        val a = DexCompat.CompatTarget(DexCompat.FORCE_RESIZE_APP_ID, "com.a")
        val b = DexCompat.CompatTarget(DexCompat.FORCE_RESIZE_APP_ID, "com.b")
        val out = """
            @@T:174042936:com.a
            @@RC:0
            @@E:0:
            @@T:174042936:com.b
            @@RC:1
            @@E:1:java.lang.SecurityException: nope
        """.trimIndent()
        val result = DexCompat.parseCompatBatchResult(listOf(a, b), out)
        assertEquals(setOf(a), result.ok)
        assertEquals("java.lang.SecurityException: nope", result.errors[b])
        assertNull(result.errors[a])
    }

    @Test
    fun `批量 compat 输出缺失或被截断时视为未确认`() {
        val a = DexCompat.CompatTarget(DexCompat.FORCE_RESIZE_APP_ID, "com.a")
        val b = DexCompat.CompatTarget(DexCompat.FORCE_RESIZE_APP_ID, "com.b")
        val truncated = "@@T:174042936:com.a\n@@RC:0\n@@T:174042936:com.b\n"
        val result = DexCompat.parseCompatBatchResult(listOf(a, b), truncated)
        assertEquals(setOf(a), result.ok)
        assertTrue(b !in result.ok)
        // 临时 rc 文件丢失时脚本输出 99：不能算成功
        val missingRc = "@@T:174042936:com.a\n@@RC:99\n"
        assertTrue(DexCompat.parseCompatBatchResult(listOf(a), missingRc).ok.isEmpty())
        assertTrue(DexCompat.parseCompatBatchResult(listOf(a), "").ok.isEmpty())
    }
}
