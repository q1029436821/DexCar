package io.github.q1029436821.dexcar.carui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DexSettingsJournalBatchReadTest {
    @Test
    fun `多键读取解析正常值 null 与空值`() {
        val out = buildString {
            append("@@K:screen_brightness\n128\n")
            append("@@K:screen_brightness_mode\nnull\n")
            append("@@K:screen_off_timeout\n\n")
        }
        val r = DexSettingsJournal.parseBatchRead(
            listOf("screen_brightness", "screen_brightness_mode", "screen_off_timeout"),
            out,
        )
        assertEquals(DexSettingsJournal.ReadResult.Ok("128"), r["screen_brightness"])
        assertEquals(DexSettingsJournal.ReadResult.Ok(null), r["screen_brightness_mode"])
        assertEquals(DexSettingsJournal.ReadResult.Ok(null), r["screen_off_timeout"])
    }

    @Test
    fun `缺标记的键返回失败而不是 null 原值`() {
        val out = "@@K:screen_brightness\n128\n"
        val r = DexSettingsJournal.parseBatchRead(
            listOf("screen_brightness", "screen_off_timeout"),
            out,
        )
        assertEquals(DexSettingsJournal.ReadResult.Ok("128"), r["screen_brightness"])
        assertTrue(r["screen_off_timeout"] is DexSettingsJournal.ReadResult.Fail)
    }

    @Test
    fun `无输出时所有键都是失败`() {
        val r = DexSettingsJournal.parseBatchRead(listOf("a", "b"), "")
        assertEquals(2, r.size)
        assertTrue(r.values.all { it is DexSettingsJournal.ReadResult.Fail })
    }

    @Test
    fun `未知键的标记不会串到其他键的值上`() {
        val out = "@@K:other_key\n999\n@@K:a\n1\n"
        val r = DexSettingsJournal.parseBatchRead(listOf("a"), out)
        assertEquals(DexSettingsJournal.ReadResult.Ok("1"), r["a"])
    }

    @Test
    fun `空键列表直接返回空结果`() {
        assertTrue(DexSettingsJournal.parseBatchRead(emptyList(), "@@K:a\n1\n").isEmpty())
    }
}