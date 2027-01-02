package io.github.q1029436821.dexcar.carui

import java.util.UUID

/**
 * 恢复日志的纯逻辑编解码：不依赖 Android / Shizuku，可以直接跑 JVM 单元测试。
 */
internal object DexJournalCodec {
    const val VERSION = "v2"
    const val NULL_MARK = "\\N"

    /** DexCar 真正会改的系统键。日志里出现别的一律视为损坏。 */
    val KNOWN_KEYS = mapOf(
        "system" to setOf("screen_brightness", "screen_brightness_mode", "screen_off_timeout", "font_scale"),
        "global" to setOf(
            "force_desktop_mode_on_external_displays",
            "enable_freeform_support",
            "enable_non_resizable_multi_window",
            // 0.3.0.10 曾写入但已证实对竖屏 size-compat 无效；保留白名单仅用于兼容旧日志还原。
            "force_resizable_activities",
            "policy_control",
        ),
    )

    private val FULL_UUID =
        Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val SHORT_ID = Regex("^[0-9a-fA-F]{8}$")

    data class Entry(
        val id: String,
        val ns: String,
        val key: String,
        val original: String?,
        val applied: String?,
        val legacy: Boolean = false,
    )

    fun isKnown(ns: String, key: String): Boolean = KNOWN_KEYS[ns]?.contains(key) == true

    /**
     * 解析一行；只接受 v2 六段和旧四段，且键必须属于 DexCar 管理范围。
     * v2 的 original / applied 是自由文本，可能含 '|'：只按前 4 个 '|' 切出结构，
     * 剩余部分按最后一个 '|' 拆成 original 与 applied（applied 取最后一段）。
     */
    fun parse(line: String): Entry? {
        if (line.startsWith("$VERSION|")) {
            val p = line.split("|", limit = 5)
            if (p.size != 5) return null
            val id = p[1]
            val ns = p[2]
            val key = p[3]
            if (!isKnown(ns, key)) return null
            if (!FULL_UUID.matches(id) && !SHORT_ID.matches(id)) return null
            val rest = p[4]
            val sep = rest.lastIndexOf('|')
            if (sep <= 0 || sep == rest.length - 1) return null
            return Entry(
                id, ns, key,
                rest.substring(0, sep).takeUnless { it == NULL_MARK },
                rest.substring(sep + 1).takeUnless { it == NULL_MARK },
            )
        }
        // 旧四段日志（值不含 '|'）：维持原来的严格四段解析。
        val p = line.split("|")
        if (p.size == 4) {
            val ns = p[0]
            val key = p[1]
            if (key.isBlank() || !isKnown(ns, key)) return null
            return Entry(
                "", ns, key,
                p[2].takeUnless { it == NULL_MARK },
                p[3].takeUnless { it == NULL_MARK },
                legacy = true,
            )
        }
        return null
    }

    fun serialize(entry: Entry): String = listOf(
        VERSION, entry.id, entry.ns, entry.key,
        entry.original ?: NULL_MARK, entry.applied ?: NULL_MARK,
    ).joinToString("|")

    /** 旧四段、8 位短 ID、重复 ID 都会被重新分配成完整 UUID。 */
    fun needsNewId(entry: Entry, seen: Set<String>): Boolean =
        entry.legacy || entry.id.isBlank() || !FULL_UUID.matches(entry.id) || entry.id in seen

    fun normalize(
        entries: List<Entry>,
        idGen: () -> String = { UUID.randomUUID().toString() },
    ): List<Entry> {
        val seen = HashSet<String>()
        return entries.map { entry ->
            val id = if (needsNewId(entry, seen)) idGen() else entry.id
            seen += id
            entry.copy(id = id, legacy = false)
        }
    }
}
