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
    /** 协议安全上限，不参与温控降档。 */
    const val MAX_FPS = 120
    /** 720P 推流码率范围：最低 3Mbps 保底清晰度，最高 6.5Mbps 防止挤占 Wi-Fi 上行。 */
    const val BITRATE_720P_MIN = 3_000_000
    const val BITRATE_720P_MAX = 6_500_000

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
    ): Int {
        val receiverFps = effectiveDexFps(requestedRefresh, declaredMaxFps)
        val base = receiverFps.coerceIn(1, MAX_FPS)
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