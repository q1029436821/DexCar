package io.github.q1029436821.dexcar.carui

/**
 * 监视主屏视频是否真正写出到接收端。
 *
 * 关键规则：以 `written`（PIPELINE 的 video_frames_written）的推进作为唯一存活信号。
 * 旧实现要求先看到 source/written 同时增长才允许进入卡顿判断，导致编码器首帧永远
 * 写不出（sourceUnits=0 writtenFrames=0，或 MediaCodec 报错后 frames=0）时 Watchdog
 * 永远不触发。这里从进入在线监视的那一刻开始计时，8 秒内没有新的写出帧就触发恢复；
 * 之后只要写出帧停止推进 8 秒（即使编码器还在产生 sourceUnits）同样触发。
 */
internal class CarUiFrameWatchdog {
    private var lastSource = -1L
    private var lastWritten = -1L
    private var lastProgressAt = 0L
    private var retryAt = 0L
    private var failedRestarts = 0

    fun observe(now: Long, eligible: Boolean, source: Long, written: Long): Boolean {
        if (!eligible || lastWritten < 0 || written < lastWritten || source < lastSource) {
            lastSource = if (eligible) source else -1L
            lastWritten = if (eligible) written else -1L
            lastProgressAt = now
            return false
        }
        lastSource = source
        if (written > lastWritten) {
            lastWritten = written
            lastProgressAt = now
        }
        return now >= retryAt && now - lastProgressAt >= STALL_MS
    }

    fun restarted(now: Long) {
        restartFinished(now, rebuilt = true)
    }

    fun restartFinished(now: Long, rebuilt: Boolean) {
        lastSource = -1L
        lastWritten = -1L
        retryAt = now + COOLDOWN_MS
        failedRestarts = if (rebuilt) 0 else failedRestarts + 1
    }

    fun shouldRetry(now: Long): Boolean =
        failedRestarts in 1 until MAX_RESTARTS && now >= retryAt

    private companion object {
        const val STALL_MS = 8_000L
        const val COOLDOWN_MS = 30_000L
        const val MAX_RESTARTS = 3
    }
}