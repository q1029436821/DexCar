package io.github.q1029436821.dexcar.carui

import android.content.Context
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

private typealias Entry = DexJournalCodec.Entry

/**
 * DeX 投屏期间改过的系统设置，用「原值 → 写入值」的事务日志保证能还原。
 *
 * 关键约束：
 * - 每条记录有唯一 ID，删除按 ID 走，不按 namespace+key 批量清
 * - 同一个键上还有未解决的旧记录时，禁止新建记录，也就禁止再改这个键：
 *   否则新记录会把“已经被改成 0 的亮度”当成原值，真正的 80 永久丢失
 * - 记录写入用 fd.sync() 落盘，清理用临时文件 + 原子替换
 */
internal object DexSettingsJournal {
    private const val TAG = "DEX-JOURNAL"
    private const val FILE = "dex-settings.journal"
    private const val NULL_MARK = "\\N"
    private const val VERSION = DexJournalCodec.VERSION

    private fun serialize(entry: Entry): String = DexJournalCodec.serialize(entry)

    private fun isKnown(ns: String, key: String): Boolean = DexJournalCodec.isKnown(ns, key)

    /** 旧记录处理结果。调用方据此决定哪些键还能不能继续改。 */
    sealed interface RestoreResult {
        data object Complete : RestoreResult
        data class Pending(val keys: Set<String>) : RestoreResult
        data class Failed(val reason: String) : RestoreResult
    }

    /** 读取系统设置的结果：区分“读到了（值可能为空）”和“读取失败”。 */
    sealed interface ReadResult {
        data class Ok(val value: String?) : ReadResult
        data class Fail(val reason: String) : ReadResult
    }

    @Volatile private var appCtx: Context? = null

    fun init(context: Context) {
        appCtx = context.applicationContext
    }

    private fun file(): File? = appCtx?.let { File(it.filesDir, FILE) }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    suspend fun read(ns: String, key: String): ReadResult {
        if (!ShizukuTools.isReady) return ReadResult.Fail("Shizuku 未就绪")
        return runCatching {
            val r = ShizukuTools.exec("settings get $ns $key", 4_000)
            if (r.code != 0) {
                ReadResult.Fail("exit=${r.code} ${r.err.take(60)}")
            } else {
                val v = r.out.trim()
                ReadResult.Ok(if (v.isEmpty() || v == "null") null else v)
            }
        }.getOrElse { ReadResult.Fail(it.message ?: "exec 异常") }
    }

    /**
     * 一次 shell 读取同一 namespace 下的多个键：每个键前打印 `@@K:<key>` 标记，
     * 返回结果与逐个 [read] 完全一致（空/null → Ok(null)；缺输出或整条命令失败 → Fail）。
     * DeX 启动准备要读 3 个 Global 开关，从 3 次 shell 拉起降为 1 次。
     */
    suspend fun readAll(ns: String, keys: List<String>): Map<String, ReadResult> {
        if (keys.isEmpty()) return emptyMap()
        if (!ShizukuTools.isReady) return keys.associateWith { ReadResult.Fail("Shizuku 未就绪") }
        val script = keys.joinToString("\n") { "echo @@K:$it; settings get $ns $it" }
        val r = runCatching { ShizukuTools.exec(script, 4_000) }.getOrElse { e ->
            return keys.associateWith { ReadResult.Fail(e.message ?: "exec 异常") }
        }
        if (r.code != 0) {
            val reason = "exit=${r.code} ${r.err.take(60)}"
            return keys.associateWith { ReadResult.Fail(reason) }
        }
        return parseBatchRead(keys, r.out)
    }

    /** 解析 [readAll] 的多键输出；缺标记的键返回 Fail，不会当成 null 原值。 */
    internal fun parseBatchRead(keys: List<String>, out: String): Map<String, ReadResult> {
        val values = HashMap<String, StringBuilder>()
        var current: String? = null
        for (raw in out.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("@@K:")) {
                val key = line.removePrefix("@@K:").trim()
                current = if (key in keys) key else null
                current?.let { values.getOrPut(it) { StringBuilder() } }
            } else if (current != null) {
                val sb = values.getValue(current)
                if (sb.isNotEmpty()) sb.append('\n')
                sb.append(raw)
            }
        }
        val result = LinkedHashMap<String, ReadResult>(keys.size)
        for (key in keys) {
            val sb = values[key]
            if (sb == null) {
                result[key] = ReadResult.Fail("缺少输出")
                continue
            }
            val v = sb.toString().trim()
            result[key] = ReadResult.Ok(if (v.isEmpty() || v == "null") null else v)
        }
        return result
    }

    /**
     * 读取全部记录。null 表示不可信（IO 失败、格式损坏、键不在白名单），
     * 调用方必须放弃改动。
     *
     * 迁移规则（写盘成功后才返回）：
     * - 旧四段格式：逐行分配独立 UUID
     * - 0.740 留下的 8 位短 ID：重新分配完整 UUID
     * - 同一文件内重复 ID：保留第一条，其余重新分配
     */
    @Synchronized
    private fun load(): List<Entry>? {
        val f = file() ?: return null
        if (!f.exists()) return emptyList()
        val lines = runCatching { f.readLines() }.getOrElse {
            DexCarRepo.log("$TAG: 日志读取失败 ${it.message}")
            return null
        }
        val entries = mutableListOf<Entry>()
        var corrupt = false
        var needsMigration = false
        for (line in lines) {
            if (line.isBlank()) continue
            val entry = DexJournalCodec.parse(line)
            if (entry == null) {
                corrupt = true
                DexCarRepo.log("$TAG: 发现无法识别或越界的记录行，按日志损坏处理")
                continue
            }
            if (entry.legacy || entry.applied == null && entry.id.isEmpty()) needsMigration = true
            entries += entry
        }
        val normalized = DexJournalCodec.normalize(entries)
        if (normalized != entries) needsMigration = true
        if (corrupt) return null
        if (!needsMigration) return entries
        if (!save(normalized)) {
            DexCarRepo.log("$TAG: 记录迁移写入失败，暂不使用日志")
            return null
        }
        DexCarRepo.log("$TAG: 记录已规范化并写回 ${normalized.size} 条")
        return normalized
    }

    /** 临时文件 + 原子替换，避免写一半留下半个日志。 */
    @Synchronized
    private fun save(entries: List<Entry>): Boolean {
        val f = file() ?: return false
        return runCatching {
            if (entries.isEmpty()) return f.delete() || !f.exists()
            val tmp = File(f.parentFile, "$FILE.tmp")
            val text = entries.joinToString("\n") { serialize(it) } + "\n"
            FileOutputStream(tmp).use { out ->
                out.write(text.toByteArray())
                out.flush()
                out.fd.sync()
            }
            runCatching {
                Files.move(
                    tmp.toPath(), f.toPath(),
                    StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE,
                )
            }.getOrElse {
                Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING)
            }
            true
        }.getOrElse {
            DexCarRepo.log("$TAG: 日志写入失败 ${it.message}")
            false
        }
    }

    /**
     * 同一个键的一组记录：倒序喂给 DexJournalChain 执行，并在这里统一记录分类日志。
     * restoreStale() 和 restoreSession() 共用它，正常退出与异常退出的语义与日志保持一致。
     */
    private suspend fun runChain(group: List<Entry>): DexJournalChain {
        val chain = DexJournalChain(group.asReversed())
        while (true) {
            val entry = chain.current() ?: break
            chain.onOutcome(
                when (restoreEntry(entry)) {
                    RestoreOutcome.RESTORED -> DexJournalChain.Raw.RESTORED
                    RestoreOutcome.SKIPPED_CHANGED -> DexJournalChain.Raw.CHANGED
                    RestoreOutcome.FAILED -> DexJournalChain.Raw.FAILED
                },
            )
        }
        val ns = group.first().ns
        val key = group.first().key
        when (chain.stop) {
            DexJournalChain.Stop.EXTERNALLY_CHANGED ->
                DexCarRepo.log("$TAG: $ns/$key 当前值已被外部修改，作废该键旧记录 ${chain.dropped().size} 条")
            DexJournalChain.Stop.CHAIN_BOUNDARY ->
                DexCarRepo.log("$TAG: $ns/$key 链路边界（较新记录已还原），更早记录作废 ${chain.dropped().size} 条")
            DexJournalChain.Stop.FAILED ->
                DexCarRepo.log("$TAG: $ns/$key 还原失败，保留该键记录 ${chain.kept().size} 条")
            DexJournalChain.Stop.NONE -> Unit
        }
        return chain
    }

    /** 会话内（正常退出）恢复结果：「设置已恢复」与「日志已清除」分开统计。 */
    data class SessionRestore(
        val restored: Int,
        val dropped: Int,
        val retained: Int,
        val cleared: Boolean,
    )

    /**
     * 会话内记录（正常退出）与 restoreStale() 共用同一套倒序 + 三态链路决策。
     */
    suspend fun restoreSession(entries: List<Entry>): SessionRestore {
        if (entries.isEmpty()) return SessionRestore(0, 0, 0, true)
        val dropped = mutableSetOf<String>()
        var restored = 0
        var retained = 0
        for ((_, group) in entries.groupBy { "${it.ns}|${it.key}" }) {
            val chain = runChain(group)
            dropped += chain.dropped()
            restored += chain.restoredCount
            retained += chain.kept().size
        }
        val cleared = if (dropped.isEmpty()) true else completeIds(dropped.toList())
        if (!cleared) DexCarRepo.log("$TAG: 会话还原日志清理写盘失败，已还原记录仍留存在文件中")
        return SessionRestore(restored, dropped.size, retained, cleared)
    }

    /** 写一条记录，返回唯一 ID；失败返回 null，调用方必须放弃修改对应的系统设置。 */
    @Synchronized
    fun record(ns: String, key: String, original: String?, applied: String?): String? {
        if (!isKnown(ns, key)) {
            DexCarRepo.log("$TAG: 拒绝记录未登记的键 $ns/$key")
            return null
        }
        val f = file() ?: return null
        val id = UUID.randomUUID().toString()
        val line = serialize(Entry(id, ns, key, original, applied)) + "\n"
        return runCatching {
            FileOutputStream(f, true).use { out ->
                out.write(line.toByteArray())
                out.flush()
                out.fd.sync()
            }
            id
        }.getOrElse {
            DexCarRepo.log("$TAG: 记录 $ns/$key 失败 ${it.message}")
            null
        }
    }

    /** 当前仍挂着未解决记录的键，格式 `ns|key`。null 表示日志读取失败（不可信）。 */
    fun unresolvedKeys(): Set<String>? = load()?.map { "${it.ns}|${it.key}" }?.toSet()

    /** 按 ID 删除记录。true 表示日志已确认写盘；false 表示读取或写盘失败（记录仍保留在文件中）。 */
    @Synchronized
    fun completeIds(ids: Collection<String>): Boolean {
        if (ids.isEmpty()) return true
        val entries = load() ?: return false
        val left = entries.filterNot { it.id in ids }
        if (left.size == entries.size) return true
        return save(left)
    }

    /** 还原一条记录并回读校验。 */
    suspend fun restoreEntry(entry: Entry): RestoreOutcome {
        val cur = read(entry.ns, entry.key)
        if (cur is ReadResult.Fail) {
            DexCarRepo.log("$TAG: 还原 ${entry.ns}/${entry.key} 读不到当前值（${cur.reason}），保留记录")
            return RestoreOutcome.FAILED
        }
        val current = (cur as ReadResult.Ok).value
        if (current != entry.applied) {
            // 不在这里写分类日志：EXTERNALLY_CHANGED 还是 CHAIN_BOUNDARY 只有链的调用方知道。
            return RestoreOutcome.SKIPPED_CHANGED
        }
        val cmd = if (entry.original == null) {
            "settings delete ${entry.ns} ${entry.key}"
        } else {
            "settings put ${entry.ns} ${entry.key} ${quote(entry.original)}"
        }
        val r = runCatching { ShizukuTools.exec(cmd, 4_000) }.getOrNull()
        if (r == null || r.code != 0) {
            DexCarRepo.log(
                "$TAG: 还原 ${entry.ns}/${entry.key} 命令失败 exit=${r?.code} err=${r?.err?.take(60)}，保留记录",
            )
            return RestoreOutcome.FAILED
        }
        val after = read(entry.ns, entry.key)
        if (after is ReadResult.Fail) {
            DexCarRepo.log("$TAG: 还原 ${entry.ns}/${entry.key} 回读失败，保留记录")
            return RestoreOutcome.FAILED
        }
        val now = (after as ReadResult.Ok).value
        val ok = now == entry.original
        if (ok) {
            DexCarRepo.log(
                "$TAG: 还原 ${entry.ns}/${entry.key} ${entry.applied ?: "(无)"} -> ${entry.original ?: "(无)"}",
            )
        } else {
            DexCarRepo.log(
                "$TAG: 还原 ${entry.ns}/${entry.key} 校验不符 期望=${entry.original ?: "(无)"} 实际=$now，保留记录",
            )
        }
        return if (ok) RestoreOutcome.RESTORED else RestoreOutcome.FAILED
    }

    enum class RestoreOutcome { RESTORED, SKIPPED_CHANGED, FAILED }

    /** 建链前处理上次残留；返回值告诉调用方哪些键还被旧记录占着。 */
    suspend fun restoreStale(): RestoreResult {
        if (!ShizukuTools.isReady) return RestoreResult.Failed("Shizuku 未就绪")
        val entries = load() ?: return RestoreResult.Failed("恢复日志读取失败")
        if (entries.isEmpty()) return RestoreResult.Complete
        val done = mutableListOf<String>()
        var restored = 0
        var retained = 0
        // 同一个键可能有多条历史记录。倒序 + 三态决策统一交给 DexJournalChain。
        for ((_, group) in entries.groupBy { "${it.ns}|${it.key}" }) {
            val chain = runChain(group)
            done += chain.dropped()
            restored += chain.restoredCount
            retained += chain.kept().size
        }
        val cleared = if (done.isEmpty()) true else completeIds(done)
        if (!cleared) DexCarRepo.log("$TAG: 残留清理写盘失败，已还原记录仍留存在文件中")
        val left = load()?.map { "${it.ns}|${it.key}" }?.toSet()
            ?: return RestoreResult.Failed("恢复日志回读失败")
        DexCarRepo.log(
            "$TAG: 残留处理 已还原=$restored 已清=${done.size} 清理写盘=$cleared 仍保留=${retained} 日志剩余键=${left.size} keys=$left",
        )
        return if (left.isEmpty()) RestoreResult.Complete else RestoreResult.Pending(left)
    }
}
