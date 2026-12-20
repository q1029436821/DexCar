package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DexCompatPrepareTest {
    private val resize = DexCompat.FORCE_RESIZE_APP_ID
    private val orientation = DexCompat.OVERRIDE_ANY_ORIENTATION_ID

    private fun changeLine(id: Int, overrides: String = ""): String {
        val suffix = if (overrides.isEmpty()) "" else "packageOverrides={$overrides}; rawOverrides={$overrides}; "
        return "ChangeId($id; name=TEST; disabled; ${suffix}overridable)"
    }

    @Test
    fun `already enabled journal entries are adopted without re-enable`() {
        val dump = changeLine(resize, "com.a=true")
        val existing = listOf(DexCompat.Entry("com.a", DexCompat.OverrideState.DEFAULT, resize))
        val plan = DexCompat.planPrepare(existing, dump, setOf("com.a"), listOf("com.a"), listOf(resize))
        assertEquals(existing, plan.adopted)
        assertTrue(plan.cleanup.isEmpty())
        assertTrue(plan.enable.isEmpty())
        assertTrue(plan.external.isEmpty())
    }

    @Test
    fun `externally enabled package without journal is recorded as external`() {
        val dump = changeLine(resize, "com.a=true")
        val plan = DexCompat.planPrepare(emptyList(), dump, setOf("com.a"), listOf("com.a"), listOf(resize))
        assertEquals(listOf(DexCompat.CompatTarget(resize, "com.a")), plan.external)
        assertTrue(plan.enable.isEmpty())
        assertTrue(plan.adopted.isEmpty())
    }

    @Test
    fun `stale journal entry whose override was externally reset is cleaned then re-enabled with original state`() {
        val dump = changeLine(resize)
        val existing = listOf(DexCompat.Entry("com.a", DexCompat.OverrideState.DISABLED, resize))
        val plan = DexCompat.planPrepare(existing, dump, setOf("com.a"), listOf("com.a"), listOf(resize))
        assertEquals(existing, plan.cleanup)
        // 清理后重新启用，必须沿用旧记录中的 original=DISABLED
        assertEquals(
            listOf(DexCompat.CompatTarget(resize, "com.a") to DexCompat.OverrideState.DISABLED),
            plan.enable,
        )
        assertTrue(plan.adopted.isEmpty())
    }

    @Test
    fun `entry removed from configured package list is cleaned and not re-enabled`() {
        val dump = changeLine(resize, "com.a=true")
        val existing = listOf(DexCompat.Entry("com.a", DexCompat.OverrideState.DEFAULT, resize))
        val plan = DexCompat.planPrepare(existing, dump, setOf("com.a"), emptyList(), listOf(resize))
        assertEquals(existing, plan.cleanup)
        assertTrue(plan.enable.isEmpty())
        assertTrue(plan.adopted.isEmpty())
    }

    @Test
    fun `uninstalled package journal entry is dropped without am cleanup`() {
        val dump = changeLine(resize)
        val existing = listOf(DexCompat.Entry("com.gone", DexCompat.OverrideState.DEFAULT, resize))
        val plan = DexCompat.planPrepare(existing, dump, setOf("com.a"), listOf("com.a", "com.gone"), listOf(resize))
        assertEquals(existing, plan.dropped)
        assertTrue(plan.cleanup.isEmpty())
        // 已安装的 com.a 仍需正常启用，只是不再为已卸载的 com.gone 跑 am cleanup
        assertEquals(
            listOf(DexCompat.CompatTarget(resize, "com.a") to DexCompat.OverrideState.DEFAULT),
            plan.enable,
        )
    }

    @Test
    fun `unreadable dump line skips target and preserves existing journal`() {
        // dump 缺少 resize 的 ChangeId 行 → 无法识别，不能清理也不能新启用
        val dump = changeLine(orientation, "com.a=true")
        val existing = listOf(DexCompat.Entry("com.a", DexCompat.OverrideState.DEFAULT, resize))
        val plan = DexCompat.planPrepare(existing, dump, setOf("com.a"), listOf("com.a"), listOf(resize, orientation))
        assertTrue(plan.cleanup.isEmpty())
        assertTrue(plan.adopted.isEmpty())
        assertTrue(plan.enable.isEmpty())
        assertEquals(listOf(DexCompat.CompatTarget(resize, "com.a")), plan.unreadable)
        // 已由外部启用的 orientation 仍识别为 external
        assertEquals(listOf(DexCompat.CompatTarget(orientation, "com.a")), plan.external)
    }

    @Test
    fun `fresh installs plan enables for every installed package and change id`() {
        val dump = changeLine(resize) + "\n" + changeLine(orientation)
        val installed = setOf("com.a", "com.b")
        val plan = DexCompat.planPrepare(
            emptyList(), dump, installed,
            listOf("com.a", "com.b", "com.third"), listOf(resize, orientation),
        )
        assertEquals(
            listOf(
                DexCompat.CompatTarget(resize, "com.a") to DexCompat.OverrideState.DEFAULT,
                DexCompat.CompatTarget(orientation, "com.a") to DexCompat.OverrideState.DEFAULT,
                DexCompat.CompatTarget(resize, "com.b") to DexCompat.OverrideState.DEFAULT,
                DexCompat.CompatTarget(orientation, "com.b") to DexCompat.OverrideState.DEFAULT,
            ),
            plan.enable,
        )
        assertTrue(plan.cleanup.isEmpty())
    }
}
