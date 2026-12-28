package io.github.q1029436821.dexcar.carui

/**
 * 车机能力驱动的 DeX 串流策略。
 *
 * 不再按电池温度、充电状态或系统 thermal status 强制降帧/降码率：
 * 车机通过 /info 声明多少帧率上限就按多少输出，码率自适应只跟随实际链路吞吐。
 * 用户显式开启“低功耗 20FPS”时仍然保留 20FPS 上限。
 */
object DexStreamPolicy {
    /** 低功耗模式的活跃上限；只有用户手动开启该选项时才生效。 */
    const val LOW_POWER_MAX_FPS = 20
    /** 默认稳态上限：多数车机热点链路/接收端在 720P 下 30FPS 更稳、编码发热明显更低。 */
    const val DEFAULT_STEADY_FPS = 30
    /** 设置项允许的稳态上限档位（30/60）。 */
    const val MAX_STEADY_FPS = 60
    /** 协议安全上限，不参与温控降档。 */
    const val MAX_FPS = 120
    /** 720P 推流码率范围：最低 3Mbps 保底清晰度，最高 6.5Mbps 防止挤占 Wi-Fi 上行。 */
    const val BITRATE_720P_MIN = 3_000_000
    const val BITRATE_720P_MAX = 6_500_000
    /** 实测 1 秒窗口超过上限后，至少降 300kbps 才值得重配编码器，避免来回抖动。 */
    private const val PEAK_GUARD_MIN_STEP_BPS = 300_000

    /**
     * 编码器 CBR/HRD 在换场景 I 帧时会短暂超出目标码率。按超出比例把下一段目标码率
     * 下调（但始终不低于下限），让后续同尺寸 I 帧也落回上限内；无需调整返回 null。
     */
    fun peakGuardTarget(
        currentBitrate: Int,
        measuredKbps: Double,
        ceilingKbps: Double,
        minBitrate: Int,
    ): Int? {
        if (currentBitrate <= minBitrate || ceilingKbps <= 0.0 || measuredKbps <= ceilingKbps) return null
        val upper = currentBitrate.toLong() - PEAK_GUARD_MIN_STEP_BPS
        if (upper < minBitrate) return null
        val scaled = (currentBitrate.toDouble() * ceilingKbps / measuredKbps).toLong()
        return scaled.coerceIn(minBitrate.toLong(), upper).toInt()
    }

    fun dexBaseBitrate(width: Int, height: Int, fps: Int): Int {
        val pixels = width.toLong() * height
        return if (pixels <= 1280L * 720L) {
            BITRATE_720P_MAX
        } else {
            (pixels * fps / 10).coerceIn(8_000_000L, 40_000_000L).toInt()
        }
    }

    fun dexActiveFps(
        requestedRefresh: Int,
        declaredMaxFps: Int?,
        lowPower: Boolean,
        steadyFpsCap: Int = DEFAULT_STEADY_FPS,
    ): Int {
        val receiverFps = effectiveDexFps(requestedRefresh, declaredMaxFps)
        val steadyCap = steadyFpsCap.coerceIn(1, MAX_FPS)
        val base = minOf(receiverFps, steadyCap).coerceIn(1, MAX_FPS)
        val low = if (lowPower) minOf(base, LOW_POWER_MAX_FPS) else base
        return low.coerceIn(1, MAX_FPS)
    }

    fun effectiveDexFps(requestedRefresh: Int, declaredMaxFps: Int?): Int {
        // 车机声明了多少上限就按多少给（1..120）；未声明时保守回退 60。
        val receiverCap = declaredMaxFps?.coerceIn(1, MAX_FPS)
        return if (requestedRefresh >= MAX_FPS) {
            receiverCap ?: 60
        } else {
            minOf(requestedRefresh.coerceIn(1, MAX_FPS), receiverCap ?: requestedRefresh.coerceIn(1, MAX_FPS))
        }
    }
}