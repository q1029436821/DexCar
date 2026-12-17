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