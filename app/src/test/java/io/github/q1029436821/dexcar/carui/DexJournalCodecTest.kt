package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DexJournalCodecTest {

    @Test
    fun `合法旧四段可以解析并标记为待迁移`() {
        val e = DexJournalCodec.parse("system|screen_brightness|80|0")!!
        assertEquals("", e.id)
        assertEquals("system", e.ns)
        assertEquals("80", e.original)
        assertEquals("0", e.applied)
        assertTrue(e.legacy)
    }

    @Test
    fun `旧四段命名空间不在白名单时拒绝`() {
        assertNull(DexJournalCodec.parse("garbage|unknown|original|applied"))
        assertNull(DexJournalCodec.parse("secure|screen_brightness|80|0"))
    }

    @Test
    fun `旧四段键不在白名单时拒绝`() {
        assertNull(DexJournalCodec.parse("system|some_random_key|80|0"))
        assertNull(DexJournalCodec.parse("global|policy_control_old|x|y"))
    }

    @Test
    fun `字段数量不对一律拒绝`() {
        assertNull(DexJournalCodec.parse("v2|abc|system|screen_brightness|80"))
        assertNull(DexJournalCodec.parse("system|screen_brightness|80|0|extra"))
        assertNull(DexJournalCodec.parse(""))
    }

    @Test
    fun `v2 六段合法记录可往返`() {
        val id = "3f2504e0-4f89-11d3-9a0c-0305e82c3301"
        val line = "v2|$id|global|enable_freeform_support|0|1"
        val e = DexJournalCodec.parse(line)!!
        assertEquals(id, e.id)
        assertEquals("1", e.applied)
        assertFalse(e.legacy)
        assertEquals(line, DexJournalCodec.serialize(e))
    }

    @Test
    fun `字体倍率键属于白名单`() {
        val id = "3f2504e0-4f89-11d3-9a0c-0305e82c3301"
        val e = DexJournalCodec.parse("v2|$id|system|font_scale|0.9|1.3")!!
        assertEquals("font_scale", e.key)
        assertEquals("0.9", e.original)
        assertEquals("1.3", e.applied)
    }

    @Test
    fun `强制可调整活动开关属于白名单`() {
        val id = "3f2504e0-4f89-11d3-9a0c-0305e82c3301"
        val e = DexJournalCodec.parse("v2|$id|global|force_resizable_activities|0|1")!!
        assertEquals("force_resizable_activities", e.key)
        assertEquals("1", e.applied)
    }

    @Test
    fun `v2 空值用 NULL_MARK 往返`() {
        val id = "3f2504e0-4f89-11d3-9a0c-0305e82c3301"
        val e = DexJournalCodec.parse("v2|$id|system|screen_brightness|\\N|0")!!
        assertNull(e.original)
        assertNull(DexJournalCodec.parse(DexJournalCodec.serialize(e))!!.original)
    }

    @Test
    fun `v2 未知键或非法 ID 拒绝`() {
        assertNull(DexJournalCodec.parse("v2|abcdef12|system|unknown_key|80|0"))
        assertNull(DexJournalCodec.parse("v2|not-an-id|system|screen_brightness|80|0"))
    }

    @Test
    fun `短 ID 与重复 ID 都会重新分配`() {
        val full = "3f2504e0-4f89-11d3-9a0c-0305e82c3301"
        val entries = listOf(
            DexJournalCodec.Entry(full, "system", "screen_brightness", "80", "0"),
            DexJournalCodec.Entry(full, "global", "enable_freeform_support", "0", "1"),
            DexJournalCodec.Entry("12345678", "system", "screen_off_timeout", "600000", "0"),
        )
        var n = 0
        val out = DexJournalCodec.normalize(entries) { "00000000-0000-0000-0000-00000000000${n++}" }
        assertEquals(3, out.map { it.id }.toSet().size)
        assertEquals(full, out[0].id)
        assertEquals(3, out.size)
        assertTrue(out.all { Regex("^[0-9a-f]{8}-[0-9a-f]{4}-").containsMatchIn(it.id) })
    }
    @Test
    fun `v2 值里含竖线也能解析并往返`() {
        val id = "3f2504e0-4f89-11d3-9a0c-0305e82c3301"
        val line = "v2|$id|global|enable_freeform_support|a|b|1"
        val e = DexJournalCodec.parse(line)!!
        assertEquals("a|b", e.original)
        assertEquals("1", e.applied)
        assertEquals(line, DexJournalCodec.serialize(e))
    }
}
