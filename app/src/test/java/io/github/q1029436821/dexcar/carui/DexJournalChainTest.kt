package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DexJournalChainTest {

    private fun entry(id: String, original: String, applied: String) =
        DexJournalCodec.Entry(id, "system", "screen_brightness", original, applied)

    /** 文件顺序：旧 → 新；Chain 接收的是新 → 旧。 */
    private fun chain(vararg e: DexJournalCodec.Entry) = DexJournalChain(e.toList())

    @Test
    fun `较新记录还原后更早记录不匹配属于链路边界`() {
        val c = chain(entry("new", "55", "0"), entry("old", "80", "0"))
        c.onOutcome(DexJournalChain.Raw.RESTORED)
        c.onOutcome(DexJournalChain.Raw.CHANGED)
        assertEquals(DexJournalChain.Stop.CHAIN_BOUNDARY, c.stop)
        assertEquals(setOf("new", "old"), c.dropped())
        assertTrue(c.kept().isEmpty())
    }

    @Test
    fun `第一条就不匹配属于外部修改`() {
        val c = chain(entry("new", "55", "0"), entry("old", "80", "0"))
        c.onOutcome(DexJournalChain.Raw.CHANGED)
        assertEquals(DexJournalChain.Stop.EXTERNALLY_CHANGED, c.stop)
        assertEquals(setOf("new", "old"), c.dropped())
    }

    @Test
    fun `最新一条失败时整条链保留`() {
        val c = chain(entry("new", "55", "0"), entry("old", "80", "0"))
        c.onOutcome(DexJournalChain.Raw.FAILED)
        assertEquals(DexJournalChain.Stop.FAILED, c.stop)
        assertEquals(setOf("new", "old"), c.kept())
        assertTrue(c.dropped().isEmpty())
    }

    @Test
    fun `已还原的新记录不回滚更早记录失败时只保留更早的`() {
        val c = chain(entry("new", "55", "0"), entry("mid", "60", "0"), entry("old", "80", "0"))
        c.onOutcome(DexJournalChain.Raw.RESTORED)
        c.onOutcome(DexJournalChain.Raw.FAILED)
        assertEquals(DexJournalChain.Stop.FAILED, c.stop)
        assertEquals(setOf("new"), c.dropped())
        assertEquals(setOf("mid", "old"), c.kept())
    }

    @Test
    fun `全部还原成功时没有停止原因`() {
        val c = chain(entry("only", "80", "0"))
        c.onOutcome(DexJournalChain.Raw.RESTORED)
        assertEquals(DexJournalChain.Stop.NONE, c.stop)
        assertEquals(setOf("only"), c.dropped())
        assertEquals(null, c.current())
    }
}
