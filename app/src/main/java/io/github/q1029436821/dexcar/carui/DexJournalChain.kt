package io.github.q1029436821.dexcar.carui

/**
 * 同一个系统键的多条历史记录的恢复决策（纯逻辑，可 JVM 测试）。
 *
 * 记录按文件顺序传入，内部从新到旧处理：
 * - 成功还原一条 → 继续往更早的走
 * - 最新一条就发现“当前值不是我们写的” → EXTERNALLY_CHANGED，整条链作废
 * - 已经成功还原过、更早的记录不匹配 → CHAIN_BOUNDARY，属于正常链路边界，不是用户改的
 * - 失败 → FAILED，整条链保留，等下次再试
 */
internal class DexJournalChain(private val group: List<DexJournalCodec.Entry>) {

    enum class Stop { NONE, EXTERNALLY_CHANGED, CHAIN_BOUNDARY, FAILED }

    enum class Raw { RESTORED, CHANGED, FAILED }

    private var index = 0
    private val droppedIds = mutableSetOf<String>()
    private val keptIds = mutableSetOf<String>()

    var stop: Stop = Stop.NONE
        private set

    /** 本次链里成功还原的记录数。 */
    var restoredCount: Int = 0
        private set

    fun current(): DexJournalCodec.Entry? =
        if (stop == Stop.NONE && index < group.size) group[index] else null

    fun onOutcome(raw: Raw) {
        val entry = group.getOrNull(index) ?: return
        when (raw) {
            Raw.RESTORED -> {
                restoredCount++
                droppedIds += entry.id
                index++
                if (index >= group.size) stop = Stop.NONE
            }
            Raw.CHANGED -> {
                stop = if (droppedIds.isEmpty()) Stop.EXTERNALLY_CHANGED else Stop.CHAIN_BOUNDARY
                // 这条和更早的一起作废
                droppedIds += group.drop(index).map { it.id }
                index = group.size
            }
            Raw.FAILED -> {
                stop = Stop.FAILED
                keptIds += group.drop(index).map { it.id }
                index = group.size
            }
        }
    }

    /** 处理完成（自然结束或显式停止）后应删除的记录 ID。 */
    fun dropped(): Set<String> = droppedIds

    /** 必须保留、下次继续尝试的记录 ID。 */
    fun kept(): Set<String> = keptIds
}
