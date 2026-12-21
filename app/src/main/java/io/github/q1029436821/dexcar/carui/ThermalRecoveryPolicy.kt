package io.github.q1029436821.dexcar.carui

/**
 * 热档恢复的滞回策略：热档只能先升后降会让帧率在热退后永远停在低档。
 * 只有回落到 MODERATE（2）及以下并持续 [holdMs] 才允许下调 appliedLevel，
 * 避免在 CRITICAL(4)/SEVERE(3) 之间来回抖动触发恢复；两次恢复之间至少间隔 [cooldownMs]。
 *
 * 纯逻辑，时间由调用方传入，便于单测。
 */
internal class ThermalRecoveryPolicy(
    private val holdMs: Long = DEFAULT_HOLD_MS,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
) {
    private var coolSince = -1L
    private var lastReliefAt = Long.MIN_VALUE / 4

    /**
     * @param now 单调时钟（elapsedRealtime）
     * @param appliedLevel 当前已生效的热档 level
     * @param currentStatus 系统当前 thermal status
     * @return 允许下调后的目标 level；不满足条件返回 null
     */
    fun observe(
        now: Long,
        appliedLevel: Int,
        currentStatus: Int,
        currentLevel: Int = StreamThermalPolicy.tuningFor(currentStatus).level,
    ): Int? {
        if (appliedLevel <= 0) {
            coolSince = -1L
            return null
        }
        // 运行期可以传入已结合充电/电池温度算出的当前档位（热档与充电温控共用一套滞回）。
        // 只有真正“凉下来”（<= MODERATE 且低于已生效档位）才开始计时；热档回升则重新计时。
        if (currentLevel >= appliedLevel || currentLevel > RECOVERY_MAX_LEVEL) {
            coolSince = -1L
            return null
        }
        if (coolSince < 0L) {
            coolSince = now
            return null
        }
        if (now - coolSince < holdMs) return null
        if (now - lastReliefAt < cooldownMs) return null
        coolSince = -1L
        lastReliefAt = now
        return currentLevel
    }

    /** 记录一次由热恢复触发的恢复时间，用于冷却窗口。 */
    fun noteRelief(now: Long) {
        lastReliefAt = now
    }

    fun reset() {
        coolSince = -1L
        lastReliefAt = Long.MIN_VALUE / 4
    }

    companion object {
        const val DEFAULT_HOLD_MS = 60_000L
        const val DEFAULT_COOLDOWN_MS = 180_000L
        private const val RECOVERY_MAX_LEVEL = 2
    }
}
