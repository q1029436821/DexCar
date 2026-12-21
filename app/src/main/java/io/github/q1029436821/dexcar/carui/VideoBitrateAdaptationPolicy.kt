package io.github.q1029436821.dexcar.carui

/**
 * DeX 视频码率的运行时自适应（只降不升，降低后交给下一窗口继续观察）。
 *
 * 日志实测 8Mbps@30fps 超过 Wi-Fi 有效吞吐时会反复丢帧恢复；这里用编码器实际输出码率
 * 与 TCP ACK 字节增量比较，连续 [consecutiveLow] 个窗口交付低于发送的 [lowRatio] 才下调，
 * 避免单个采样抖动或关键帧尖峰误触发。
 *
 * 另外日志实测车机热点在 5GHz 下会把手机 TX 链路降到 6~13Mbps：此时 TCP ACK 仍能
 * 缓慢前进（ACK 字节比不低），但 RTT 从 ~16ms 涨到 180~280ms、发送队列堆积，视频
 * 占满 Wi-Fi 队列后音频 UDP 发包开始 wouldBlock（AUDIO-UDP-DROP）。因此还增加一条
 * 基于 TCP RTT / 发送队列的快速拥塞下调路径：连续 [congestionStreakNeeded] 次新鲜
 * 采样拥塞就按 [congestionStepFactor] 和内核交付速率共同限速，给音频留出余量。
 * 纯逻辑，便于单测。
 */
internal class VideoBitrateAdaptationPolicy(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val consecutiveLow: Int = DEFAULT_CONSECUTIVE_LOW,
    private val lowRatio: Double = DEFAULT_LOW_RATIO,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val stepFactor: Double = DEFAULT_STEP_FACTOR,
    private val headroom: Double = DEFAULT_HEADROOM,
    private val minBitrate: Int = DEFAULT_MIN_BITRATE,
    private val congestionRttUs: Long = DEFAULT_CONGESTION_RTT_US,
    private val congestionQueuedBytes: Long = DEFAULT_CONGESTION_QUEUED_BYTES,
    private val congestionStreakNeeded: Int = DEFAULT_CONGESTION_STREAK,
    private val congestionCooldownMs: Long = DEFAULT_CONGESTION_COOLDOWN_MS,
    private val congestionStepFactor: Double = DEFAULT_CONGESTION_STEP_FACTOR,
    private val congestionHeadroom: Double = DEFAULT_CONGESTION_HEADROOM,
) {
    private var baselineAt = -1L
    private var baselineAcked = -1L
    private var baselineWritten = -1L
    private var lowStreak = 0
    private var lastAdjustAt = Long.MIN_VALUE / 4
    private var congestionStreak = 0
    private var lastCongestionAdjustAt = Long.MIN_VALUE / 4
    var unsupported: Boolean = false
        private set
    var lastDeliveryBps: Long = 0L
        private set
    var lastRatio: Double = 0.0
        private set
    var lastTrigger: String = ""
        private set

    fun resetForNewEncoder() {
        baselineAt = -1L
        baselineAcked = -1L
        baselineWritten = -1L
        lowStreak = 0
        lastAdjustAt = Long.MIN_VALUE / 4
        congestionStreak = 0
        lastCongestionAdjustAt = Long.MIN_VALUE / 4
        lastTrigger = ""
        unsupported = false
    }

    fun markUnsupported() {
        unsupported = true
    }

    /**
     * 喂入当前管线快照；返回应应用的新码率（bps），无需调整返回 null。
     * [currentBitrate] 是当前配置码率，[measuredSentBps] 是编码器最近一秒实测输出码率。
     * [rttUs] 来自 TCP_INFO rtt_us，[deliveryBytesPerSec] 来自 TCP_INFO delivery_rate（字节/秒），
     * [queuedBytes] 来自 TIOCOUTQ。后三项为可选，缺省时只走原有的交付比路径。
     */
    fun onSample(
        now: Long,
        ackedBytes: Long?,
        sampleAgeMs: Long?,
        writtenFrames: Long,
        tcpState: Int,
        currentBitrate: Int,
        measuredSentBps: Long,
        rttUs: Long? = null,
        deliveryBytesPerSec: Long? = null,
        queuedBytes: Long? = null,
    ): Int? {
        if (unsupported || currentBitrate <= minBitrate) return null
        val acked = ackedBytes ?: return null
        if (tcpState != 1 || sampleAgeMs == null || sampleAgeMs > MAX_SAMPLE_AGE_MS) {
            congestionStreak = 0
            resetBaseline(now, acked, writtenFrames)
            return null
        }

        // 快速拥塞路径：优先看新鲜 TCP 采样里的 RTT / 发送队列。ACK 比可能因车机内核
        // 持续收包而看起来正常，但 RTT 已明显膨胀时 Wi-Fi 上行队列已被视频塞满，必须
        // 先降视频码率，避免随后音频 UDP 发送缓冲溢出。
        if (measuredSentBps > 0L && writtenFrames >= MIN_FRAMES_PER_WINDOW) {
            val congested = (rttUs != null && rttUs >= congestionRttUs) ||
                (queuedBytes != null && queuedBytes >= congestionQueuedBytes)
            if (congested) congestionStreak++ else congestionStreak = 0
            if (congestionStreak >= congestionStreakNeeded &&
                now - lastCongestionAdjustAt >= congestionCooldownMs) {
                val deliveryBits = deliveryBytesPerSec?.takeIf { it > 0L }?.let { it * 8L }
                val proposed = minOf(
                    (currentBitrate * congestionStepFactor).toLong(),
                    deliveryBits?.let { (it * congestionHeadroom).toLong() } ?: Long.MAX_VALUE,
                )
                val target = proposed.coerceAtLeast(minBitrate.toLong())
                    .coerceAtMost(currentBitrate - MIN_STEP_BPS).toInt()
                if (target >= minBitrate && target < currentBitrate) {
                    congestionStreak = 0
                    lastCongestionAdjustAt = now
                    lastAdjustAt = now
                    lastDeliveryBps = deliveryBits ?: 0L
                    lastRatio = if (deliveryBits != null && measuredSentBps > 0L) {
                        deliveryBits.toDouble() / measuredSentBps
                    } else {
                        0.0
                    }
                    lastTrigger = TRIGGER_CONGESTION
                    return target
                }
            }
        } else {
            congestionStreak = 0
        }

        if (baselineAt < 0L || acked < baselineAcked || writtenFrames <= baselineWritten) {
            resetBaseline(now, acked, writtenFrames)
            return null
        }
        val elapsed = now - baselineAt
        if (elapsed < windowMs) return null
        val writtenDelta = writtenFrames - baselineWritten
        val ackedDelta = acked - baselineAcked
        resetBaseline(now, acked, writtenFrames)
        if (elapsed > windowMs * MAX_WINDOW_STALE_FACTOR || writtenDelta < MIN_FRAMES_PER_WINDOW) {
            lowStreak = 0
            return null
        }
        if (measuredSentBps <= 0L) {
            lowStreak = 0
            return null
        }
        val deliveryBps = ackedDelta * 8_000L / elapsed
        val ratio = deliveryBps.toDouble() / measuredSentBps
        lastDeliveryBps = deliveryBps
        lastRatio = ratio
        if (ratio < lowRatio) lowStreak++ else lowStreak = 0
        if (lowStreak < consecutiveLow) return null
        if (now - lastAdjustAt < cooldownMs) return null
        val proposed = minOf((currentBitrate * stepFactor).toLong(), (deliveryBps * headroom).toLong())
        val target = proposed.coerceAtLeast(minBitrate.toLong()).coerceAtMost(currentBitrate - MIN_STEP_BPS).toInt()
        if (target >= currentBitrate || target < minBitrate) {
            lowStreak = 0
            return null
        }
        lowStreak = 0
        lastAdjustAt = now
        lastTrigger = TRIGGER_LOW_DELIVERY
        return target
    }

    private fun resetBaseline(now: Long, acked: Long, writtenFrames: Long) {
        baselineAt = now
        baselineAcked = acked
        baselineWritten = writtenFrames
    }

    companion object {
        const val DEFAULT_WINDOW_MS = 2_500L
        const val DEFAULT_CONSECUTIVE_LOW = 2
        const val DEFAULT_LOW_RATIO = 0.80
        const val DEFAULT_COOLDOWN_MS = 8_000L
        const val DEFAULT_STEP_FACTOR = 0.85
        const val DEFAULT_HEADROOM = 0.92
        const val DEFAULT_MIN_BITRATE = 2_000_000
        const val DEFAULT_CONGESTION_RTT_US = 120_000L
        const val DEFAULT_CONGESTION_QUEUED_BYTES = 160L * 1024L
        const val DEFAULT_CONGESTION_STREAK = 2
        const val DEFAULT_CONGESTION_COOLDOWN_MS = 2_500L
        const val DEFAULT_CONGESTION_STEP_FACTOR = 0.65
        const val DEFAULT_CONGESTION_HEADROOM = 0.55
        const val TRIGGER_LOW_DELIVERY = "delivery_low"
        const val TRIGGER_CONGESTION = "tcp_congestion"
        private const val MAX_SAMPLE_AGE_MS = 2_000L
        private const val MIN_FRAMES_PER_WINDOW = 10L
        private const val MAX_WINDOW_STALE_FACTOR = 3L
        private const val MIN_STEP_BPS = 250_000L
    }
}
