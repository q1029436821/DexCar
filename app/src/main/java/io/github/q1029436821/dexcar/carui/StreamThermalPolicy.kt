package io.github.q1029436821.dexcar.carui

/**
 * Adaptive stream limits for Android thermal states.
 *
 * Thermal status comes from PowerManager:
 * 0 NONE, 1 LIGHT, 2 MODERATE, 3 SEVERE, 4 CRITICAL, 5 EMERGENCY, 6 SHUTDOWN.
 * Only MODERATE and above step the stream down; LIGHT is normal driving warmth.
 * 热档在会话内先升后降受 ThermalRecoveryPolicy 滞回约束：只有回落到 MODERATE 及以下
 * 并持续足够久才允许下调。运行期只调整帧率目标和码率，不重建虚拟屏，避免闪屏、
 * 任务丢失和音频中断。
 */
data class ThermalStreamTuning(
    val level: Int,
    val fpsCap: Int?,
    val bitrateScale: Double,
    val label: String,
) {
    fun applyFps(fps: Int): Int = fpsCap?.let { minOf(fps, it) } ?: fps
}

/**
 * 充电/电池温度上下文。硬件 thermal status 往往要等 SoC 已经明显发热才升档，
 * 而“边充边投屏”在 38~40°C 就会开始限制充电电流；提前降载比等硬件 critical 更有效。
 */
data class ThermalGuardContext(
    val charging: Boolean = false,
    val batteryTempC: Float? = null,
)

object StreamThermalPolicy {
    /** 边充边用时电池温度达到该值即进入温控保护档（24fps / 0.60 码率）。 */
    const val WARM_CHARGE_TEMP_C = 38.5f
    const val GUARD_MODERATE_TEMP_C = 40.0f
    const val GUARD_SEVERE_TEMP_C = 42.0f
    const val GUARD_CRITICAL_TEMP_C = 44.0f

    /** 充电温控档：比硬件 thermal 档更积极，优先保住充电电流、导航与音乐不中断。 */
    private val GUARD_WARM = ThermalStreamTuning(1, 24, 0.60, "thermal_guard_warm")
    private val GUARD_MODERATE = ThermalStreamTuning(3, 20, 0.48, "thermal_guard_moderate")
    private val GUARD_SEVERE = ThermalStreamTuning(4, 18, 0.36, "thermal_guard_severe")
    private val GUARD_CRITICAL = ThermalStreamTuning(5, 15, 0.25, "thermal_guard_critical")
    /** DeX 活跃态上限：车机、编码器、虚拟屏与 Rust 引擎统一按同一目标配置。 */
    const val DEX_ACTIVE_MAX_FPS = 30
    /** 低功耗模式的活跃上限；必须严格低于普通 DeX 上限才有意义。 */
    const val DEX_LOW_POWER_MAX_FPS = 20
    val NORMAL = ThermalStreamTuning(0, null, 1.0, "none")

    fun tuningFor(status: Int): ThermalStreamTuning = when {
        status >= 4 -> ThermalStreamTuning(4, 20, 0.45, "critical")
        status == 3 -> ThermalStreamTuning(3, 24, 0.65, "severe")
        status == 2 -> ThermalStreamTuning(2, 30, 0.75, "moderate")
        else -> NORMAL
    }

    /**
     * 结合硬件 thermal status、充电状态与电池温度的最终流控档位。
     *
     * - 未充电且电池不烫：与 [tuningFor] 完全一致，保持原有行为；
     * - 充电中且温度 ≥ [WARM_CHARGE_TEMP_C]（或硬件已报 LIGHT 及以上）：提前降到 24fps/0.60；
     * - 温度继续升高或硬件档位升级时逐级降到 20fps/0.48、18fps/0.36、15fps/0.25，
     *   大幅减少编码器与 Wi-Fi 上行发热，让手机在充电时不再因过热停充。
     */
    fun tuningFor(status: Int, guard: ThermalGuardContext): ThermalStreamTuning {
        val temp = guard.batteryTempC
        val warmCharge = (guard.charging && (status >= 1 || (temp != null && temp >= WARM_CHARGE_TEMP_C))) ||
            (temp != null && temp >= GUARD_MODERATE_TEMP_C)
        if (!warmCharge) return tuningFor(status)
        return when {
            status >= 4 || (temp != null && temp >= GUARD_CRITICAL_TEMP_C) -> GUARD_CRITICAL
            status == 3 || (temp != null && temp >= GUARD_SEVERE_TEMP_C) -> GUARD_SEVERE
            status == 2 || (temp != null && temp >= GUARD_MODERATE_TEMP_C) -> GUARD_MODERATE
            else -> GUARD_WARM
        }
    }

    /**
     * Auto refresh may use 120Hz only when the receiver explicitly declares it.
     * A missing /info cap must not silently launch an uncapped 120Hz 4K stream;
     * fall back to 60Hz, or to the user's fixed 30/60 choice.
     */
    /**
     * DeX 活跃帧率：以 30FPS 为上限，同时受车机声明上限与当前热档约束。
     * 虚拟屏 refresh、编码器目标帧率、Rust 引擎配置都走这一个函数，避免三处各算各的。
     */
    fun dexActiveFps(
        requestedRefresh: Int,
        declaredMaxFps: Int?,
        lowPower: Boolean,
        thermalStatus: Int,
        guard: ThermalGuardContext = ThermalGuardContext(),
    ): Int {
        val receiverFps = effectiveDexFps(requestedRefresh, declaredMaxFps)
        val base = receiverFps.coerceAtMost(DEX_ACTIVE_MAX_FPS)
        val low = if (lowPower) minOf(base, DEX_LOW_POWER_MAX_FPS) else base
        return tuningFor(thermalStatus, guard).applyFps(low).coerceIn(1, DEX_ACTIVE_MAX_FPS)
    }

    fun effectiveDexFps(requestedRefresh: Int, declaredMaxFps: Int?): Int {
        // 车机声明了多少上限就按多少给（1..120 自适应范围）；未声明时保守回退 60。
        val receiverCap = declaredMaxFps?.coerceIn(1, 120)
        return if (requestedRefresh >= 120) {
            receiverCap ?: 60
        } else {
            minOf(requestedRefresh.coerceIn(1, 120), receiverCap ?: requestedRefresh.coerceIn(1, 120))
        }
    }
}