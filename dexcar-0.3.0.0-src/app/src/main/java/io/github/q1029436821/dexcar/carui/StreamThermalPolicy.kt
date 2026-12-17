package io.github.q1029436821.dexcar.carui

/**
 * Adaptive stream limits for Android thermal states.
 *
 * Thermal status comes from PowerManager:
 * 0 NONE, 1 LIGHT, 2 MODERATE, 3 SEVERE, 4 CRITICAL, 5 EMERGENCY, 6 SHUTDOWN.
 * Only MODERATE and above step the stream down; LIGHT is normal driving warmth.
 * The caps are deliberately one-way inside a session: once cooled we keep the
 * lower rate until the next connection instead of rebuilding back and forth.
 */
data class ThermalStreamTuning(
    val level: Int,
    val fpsCap: Int?,
    val bitrateScale: Double,
    val label: String,
) {
    fun applyFps(fps: Int): Int = fpsCap?.let { minOf(fps, it) } ?: fps
}

object StreamThermalPolicy {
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
    ): Int {
        val receiverFps = effectiveDexFps(requestedRefresh, declaredMaxFps)
        val base = receiverFps.coerceAtMost(DEX_ACTIVE_MAX_FPS)
        val low = if (lowPower) minOf(base, DEX_LOW_POWER_MAX_FPS) else base
        return tuningFor(thermalStatus).applyFps(low).coerceIn(1, DEX_ACTIVE_MAX_FPS)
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