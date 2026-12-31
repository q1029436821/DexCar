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

    /**
     * 带容忍窗口与恢复的码率上限保护。
     *
     * 编码器 1 秒统计天然会因 I 帧/场景切换出现小幅越界：不能一超就砍，
     * 也不能只降不升把 6.5Mbps 永久压到 4.5Mbps。策略：
     * - 超过上限 + max(120kbps, 2%) 才算超限；
     * - 连续两个新的实测样本都超限才小幅下调（按超量比例，最多 1Mbps，最低 150kbps）；
     * - 只回收保护自己砍掉的额度；稳定 15 秒且实测不高于当前目标 3% 后分步恢复；
     * - ABR / 切屏恢复保护等外部调整会清空可恢复额度，避免互相拉扯。
     */
    class PeakBitrateGuard(
        private val ceilingKbps: Double,
        private val minBitrate: Int,
    ) {
        private var overStreak = 0
        private var stableSinceMs = 0L
        private var recoverableBps = 0

        private val toleranceKbps: Double = maxOf(120.0, ceilingKbps * 0.02)

        fun onMeasure(nowMs: Long, currentBitrate: Int, measuredKbps: Double): Int? {
            if (ceilingKbps <= 0.0 || measuredKbps <= 0.0 || currentBitrate <= 0) return null
            if (measuredKbps > ceilingKbps + toleranceKbps) {
                stableSinceMs = 0L
                overStreak++
                if (overStreak < 2 || currentBitrate <= minBitrate) return null
                overStreak = 0
                val excessKbps = measuredKbps - ceilingKbps
                val stepKbps = (kotlin.math.ceil(excessKbps * 0.8 / 50.0) * 50.0)
                    .coerceIn(150.0, 1_000.0)
                val target = maxOf(minBitrate, currentBitrate - (stepKbps * 1000.0).toInt())
                if (target >= currentBitrate) return null
                recoverableBps += currentBitrate - target
                return target
            }
            overStreak = 0
            if (recoverableBps <= 0 || currentBitrate < minBitrate) return null
            if (measuredKbps > currentBitrate / 1000.0 * 1.03) {
                stableSinceMs = 0L
                return null
            }
            if (stableSinceMs == 0L) {
                stableSinceMs = nowMs
                return null
            }
            if (nowMs - stableSinceMs < 15_000L) return null
            val step = minOf(recoverableBps, maxOf(200_000, recoverableBps / 2))
            val target = (currentBitrate + step).coerceAtMost(Int.MAX_VALUE)
            recoverableBps -= step
            stableSinceMs = nowMs
            return target
        }

        /** 码率被 ABR、切屏恢复保护或其他外部逻辑改写时调用。 */
        fun resetRecovery() {
            overStreak = 0
            stableSinceMs = 0L
            recoverableBps = 0
        }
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