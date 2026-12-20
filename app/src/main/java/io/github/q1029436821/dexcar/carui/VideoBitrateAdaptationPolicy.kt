package io.github.q1029436821.dexcar.carui

/**
 * DeX 视频码率的运行时自适应（只降不升，降低后交给下一窗口继续观察）。
 *
 * 日志实测 8Mbps@30fps 超过 Wi-Fi 有效吞吐时会反复丢帧恢复；这里用编码器实际输出码率
 * 与 TCP ACK 字节增量比较，连续 [consecutiveLow] 个窗口交付低于发送的 [lowRatio] 才下调，
 * 避免单个采样抖动或关键帧尖峰误触发。纯逻辑，便于单测。
 */
internal class VideoBitrateAdaptationPolicy(
    private val windowMs: Long = DEFAULT_WINDOW_MS,
    private val consecutiveLow: Int = DEFAULT_CONSECUTIVE_LOW,
    private val lowRatio: Double = DEFAULT_LOW_RATIO,
    private val cooldownMs: Long = DEFAULT_COOLDOWN_MS,
    private val stepFactor: Double = DEFAULT_STEP_FACTOR,
    private val headroom: Double = DEFAULT_HEADROOM,
    private val minBitrate: Int = DEFAULT_MIN_BITRATE,
) {
    private var baselineAt = -1L
    private var baselineAcked = -1L
    private var baselineWritten = -1L
    private var lowStreak = 0
    private var lastAdjustAt = Long.MIN_VALUE / 4
    var unsupported: Boolean = false
        private set
    var lastDeliveryBps: Long = 0L
        private set
    var lastRatio: Double = 0.0
        private set

    fun resetForNewEncoder() {
        baselineAt = -1L
        baselineAcked = -1L
        baselineWritten = -1L
        lowStreak = 0
        lastAdjustAt = Long.MIN_VALUE / 4
        unsupported = false
    }

    fun markUnsupported() {
        unsupported = true
    }

    /**
     * 喂入当前管线快照；返回应应用的新码率（bps），无需调整返回 null。
     * [currentBitrate] 是当前配置码率，[measuredSentBps] 是编码器最近一秒实测输出码率。
     */
    fun onSample(
        now: Long,
        ackedBytes: Long?,
        sampleAgeMs: Long?,
        writtenFrames: Long,
        tcpState: Int,
        currentBitrate: Int,
        measuredSentBps: Long,
    ): Int? {
        if (unsupported || currentBitrate <= minBitrate) return null
        val acked = ackedBytes ?: return null
        if (tcpState != 1 || sampleAgeMs == null || sampleAgeMs > MAX_SAMPLE_AGE_MS) {
            resetBaseline(now, acked, writtenFrames)
            return null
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
        private const val MAX_SAMPLE_AGE_MS = 2_000L
        private const val MIN_FRAMES_PER_WINDOW = 10L
        private const val MAX_WINDOW_STALE_FACTOR = 3L
        private const val MIN_STEP_BPS = 250_000L
    }
}
