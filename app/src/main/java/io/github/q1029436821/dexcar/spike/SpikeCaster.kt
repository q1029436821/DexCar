package io.github.q1029436821.dexcar.spike

import android.media.MediaCodec
import android.media.MediaCodecList
import io.github.q1029436821.dexcar.settings.HardwareVideoSupport
import io.github.q1029436821.dexcar.settings.VideoCodec
import io.github.q1029436821.dexcar.settings.VideoCodecPolicy
import io.github.q1029436821.dexcar.settings.VideoEncoderMode
import io.github.q1029436821.dexcar.settings.VideoHardwareCapabilities
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Handler
import android.os.HandlerThread
import android.os.Bundle
import android.os.SystemClock
import android.view.Surface
import io.github.q1029436821.dexcar.core.MainScreenFirstFrame
import io.github.q1029436821.dexcar.core.MapProjectionStatistics
import io.github.q1029436821.dexcar.core.RustCoreBridge

/**
 * Production D1/D2 encoder: Surface → hardware HEVC / AVC fallback → explicit-codec JNI.
 *
 * Virtual displays are owned by the shell service; this class owns only encoding resources.
 *
 * 关键细节（踩了会表现为「编码器在跑、车机还是待机卡片」）：
 *  - 首帧必须带 SPS/PPS——`screen.rs` 只有看到 SPS/PPS 才发 VideoConfig，否则丢帧；
 *    这里用 `KEY_PREPEND_HEADER_TO_SYNC_FRAMES` + 自己把 csd 拼到关键帧前面，双保险。
 *  - `nativeSetVideoSize` 只改画布宽高，不触发 VideoConfig；先调它，帧里再带 SPS。
 */
class SpikeCaster(
    private val width: Int = 1920,
    private val height: Int = 720,
    private val fps: Int = 60,
    private val bitrate: Int = 8_000_000,
    private val tag: String = "S3",
    val preferredCodec: VideoCodec = VideoCodec.H264,
    val receiverRateLimited: Boolean = false,
    private val independentOutput: ((ByteArray, Long, VideoCodec) -> Unit)? = null,
    val encoderMode: VideoEncoderMode = VideoEncoderMode.PLATFORM,
    engineToken: Long = 0L,
    private val projectionTimestamps: Boolean = false,
) {

    private val lock = Any()
    private val frameAdmission = VideoFrameAdmission(engineToken)
    internal val videoEngineToken get() = frameAdmission.binding.engineToken
    private var codec: MediaCodec? = null
    private var inputSurface: Surface? = null
    private var thread: HandlerThread? = null

    /**
     * 编码器一旦通过 onError 报告错误，异步 Surface 输入链路就无法安全原地恢复。
     * 记录首个错误并停止继续向 Rust 推帧，由 CarUiCaster 的恢复管理器执行完整重建：
     * stop() 释放失效的 MediaCodec/InputSurface → startLocked() 新建编码器与虚拟屏 Surface
     * → 请求新的 IDR。
     */
    private val fatalError = java.util.concurrent.atomic.AtomicReference<String?>(null)
    internal val fatalEncoderError: String? get() = fatalError.get()

    @Volatile
    private var running = false

    /** P2：双屏切源时暂停/恢复本编码器向 Rust 推帧（编码器本身继续跑，切换时只需 requestSyncFrame）。 */
    @Volatile
    private var pushing = true

    private val csdFromConfig = java.io.ByteArrayOutputStream()
    private val csdFromFormat = java.io.ByteArrayOutputStream()

    private val outputStatistics = VideoOutputStatistics()
    @Volatile internal var mapProjectionStatistics: MapProjectionStatistics? = null
    @Volatile internal var encodedFrameCount = 0L
        private set
    @Volatile internal var firstEncodedAtMs = 0L
        private set
    @Volatile internal var firstFrameTrace: MainScreenFirstFrame? = null
        private set
    private var loggedTraceKey = false
    private data class FirstKeyLog(val trace: MainScreenFirstFrame, val ptsUs: Long, val bytes: Int, val uptimeMs: Long)
    private var lastPtsUs = 0L
    private var ptsUnitWarned = false

    private val latencies = LongArray(2048)
    private var latIdx = 0
    private val gaps = LongArray(2048)
    private var gapIdx = 0

    @Volatile var actualCodec: VideoCodec = VideoCodec.H264
        private set

    @Volatile internal var lastMeasuredOutputFps: Double = 0.0
        private set
    /** 最近一秒编码器实际输出码率（kbps），供 CarUiCaster 做拥塞码率自适应。 */
    @Volatile internal var lastMeasuredKbps: Double = 0.0
        private set
    /** 最近一次 1 秒码率统计的完成时刻（elapsedRealtime），用于保证每个实测样本只触发一次策略。 */
    @Volatile internal var lastMeasureAtMs: Long = 0L
        private set
    @Volatile internal var lastFrameRateUpdateMs: Long = 0L
        private set
    @Volatile internal var lastFrameRateRequested: Int = fps
        private set
    @Volatile internal var encoderHardwareAccelerated: Boolean = false
        private set
    @Volatile private var dynamicFps: Int = fps

    val isRunning: Boolean get() = running

    /** 编码器 InputSurface：可以由 shell UserService 拿去建屏（S3 推荐路径）。 */
    val encoderSurface: Surface? get() = inputSurface

    /**
     * 启动后编码链路自检：读取编码器实际 inputFormat，确认是否真的落到
     * 硬件编码器 + Surface 输入 + 目标分辨率/帧率，供连接日志直接核对。
     */
    fun encoderSelfCheckLine(): String {
        val c = codec
        val input = runCatching { c?.inputFormat }.getOrNull()
        fun int(key: String): Int? = runCatching { input?.getInteger(key) }.getOrNull()
        val reportedColor = int(MediaFormat.KEY_COLOR_FORMAT)?.takeIf { it != 0 }
        val expectedColor = MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface
        val info = EncoderSelfCheckInfo(
            codecName = runCatching { c?.name }.getOrNull(),
            mime = actualCodec.mime,
            requestedWidth = width,
            requestedHeight = height,
            requestedFps = fps,
            actualWidth = int(MediaFormat.KEY_WIDTH)?.takeIf { it > 0 } ?: width,
            actualHeight = int(MediaFormat.KEY_HEIGHT)?.takeIf { it > 0 } ?: height,
            actualFps = int(MediaFormat.KEY_FRAME_RATE)?.takeIf { it > 0 } ?: fps,
            bitrateKbps = bitrate / 1000,
            colorFormat = reportedColor ?: expectedColor,
            colorReported = reportedColor != null,
            expectedColorFormat = expectedColor,
            surfaceValid = inputSurface?.isValid == true,
            hardware = encoderHardwareAccelerated,
            encoderMode = encoderMode.name,
        )
        return info.line()
    }

    /** P2：切源时暂停/恢复推帧；暂停期间仍排空编码器，恢复时先请求关键帧。 */
    fun setPushing(enabled: Boolean) {
        synchronized(lock) {
            if (pushing != enabled) {
                if (!enabled) mapProjectionStatistics?.stop()
                val mapRun = if (enabled) mapProjectionStatistics?.start(videoEngineToken) else null
                outputStatistics.setActive(mapRun?.startedAtNs ?: System.nanoTime(), enabled)
                resetOutputTiming()
            }
            if (enabled && !pushing) frameAdmission.requireKeyFrame()
            pushing = enabled
        }
    }

    internal fun traceFirstFrame(trace: MainScreenFirstFrame?) = synchronized(lock) {
        firstFrameTrace = trace
        loggedTraceKey = false
    }

    internal fun rebindVideoEngine(engineToken: Long, trace: MainScreenFirstFrame?) = synchronized(lock) {
        traceFirstFrame(trace)
        // Self-rendered virtual displays and the fullscreen compositor use a monotonic
        // surface timestamp. A callback already queued by MediaCodec can start after this bind.
        val mapRun = if (pushing) mapProjectionStatistics?.start(engineToken) else null
        val rebindAtNs = mapRun?.startedAtNs ?: System.nanoTime()
        outputStatistics.start(rebindAtNs, pushing)
        resetOutputTiming()
        if (independentOutput != null) return@synchronized
        // Publish the canvas before any keyframe can enter the replacement engine.
        if (pushing) RustCoreBridge.nativeSetVideoSize(width, height, engineToken)
        frameAdmission.requireKeyFrame(engineToken, earliestPresentationUs = rebindAtNs / 1_000)
        if (pushing) requestSyncFrame()
    }

    internal fun reportVideoSize(expectedEngineToken: Long = videoEngineToken) {
        if (independentOutput == null && expectedEngineToken != 0L && videoEngineToken == expectedEngineToken) {
            RustCoreBridge.nativeSetVideoSize(width, height, expectedEngineToken)
        }
    }

    /** P2：暂停/恢复编码器（MediaCodec suspend 丢帧，不释放 InputSurface/显示）。 */
    fun setSuspended(suspended: Boolean) {
        if (fatalError.get() != null) return
        synchronized(lock) {
            runCatching {
                codec?.setParameters(
                    Bundle().apply {
                        putInt(MediaCodec.PARAMETER_KEY_SUSPEND, if (suspended) 1 else 0)
                    },
                )
            }
        }
    }

    /**
     * 运行期调整编码码率（bps）。标准 MediaCodec 参数是 PARAMETER_KEY_VIDEO_BITRATE；
     * 返回 false 表示编码器/HAL 不支持或当前不可用，调用方应停止后续运行时调码率。
     */
    fun updateBitrate(targetBps: Int): Boolean {
        val target = targetBps.coerceIn(500_000, 40_000_000)
        if (fatalError.get() != null) return false
        synchronized(lock) {
            val c = codec ?: return false
            val result = runCatching {
                c.setParameters(
                    Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, target) },
                )
            }
            val ok = result.isSuccess
            SpikeReport.add(tag, "ABR: requested=${target / 1000}kbps result=" +
                if (ok) "ok" else "unsupported:${result.exceptionOrNull()?.message ?: "error"}")
            return ok
        }
    }

    /** 让编码器立即产出关键帧（切源后解码器需要 IDR + SPS/PPS 重新同步）。 */
    fun requestSyncFrame() {
        if (fatalError.get() != null) return
        synchronized(lock) {
            runCatching {
                codec?.setParameters(
                    Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) },
                )
            }
        }
    }

    /**
     * 运行期调整帧率上限，避免单纯为了 30/60FPS 或空闲降帧就重建整条虚拟屏链路。
     * Surface 输入模式下 KEY_MAX_FPS_TO_ENCODER 让编码器丢弃超出上限的输入帧；
     * setFrameRate 给 SurfaceFlinger 同步生产端上限。返回 false 表示 HAL 拒绝，
     * 调用方对持续性的热/低功耗档位才回退到受控重建。
     */
    fun updateFrameRate(targetFps: Int): Boolean {
        val target = targetFps.coerceIn(1, 120)
        if (fatalError.get() != null) return false
        synchronized(lock) {
            val c = codec ?: return false
            val previous = dynamicFps
            if (target == previous) return true
            val params = Bundle().apply {
                putInt(MediaFormat.KEY_FRAME_RATE, target)
                putFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, target.toFloat())
                putInt(MediaFormat.KEY_OPERATING_RATE, target)
            }
            val result = runCatching {
                c.setParameters(params)
                inputSurface?.setFrameRate(
                    target.toFloat(),
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ALWAYS,
                )
            }
            val ok = result.isSuccess
            if (ok) dynamicFps = target
            lastFrameRateRequested = target
            lastFrameRateUpdateMs = SystemClock.elapsedRealtime()
            SpikeReport.add(tag, "FPS-DYN: requested=$target previous=$previous result=" +
                if (ok) "ok" else "unsupported:${result.exceptionOrNull()?.message ?: "error"}")
            return ok
        }
    }

    /** 只启编码器，不建屏（建屏交给 shell UserService / 调用方）。 */
    fun startEncoder(): String {
        if (running) return "已经在跑"
        val requestedCodec = if (encoderMode == VideoEncoderMode.SOFTWARE_ONLY) VideoCodec.H264 else preferredCodec
        VideoCodecPolicy.start(requestedCodec) { selected ->
            try { startEncoderForCodec(selected) }
            catch (error: Exception) {
                if (selected == VideoCodec.HEVC) SpikeReport.add(tag, "HEVC 硬件编码不可用，重建 H.264: ${error.message}")
                throw error
            }
        }
        return encoderStarted()
    }

    internal fun startHardwareEncoder(selected: VideoCodec, support: HardwareVideoSupport): String {
        check(encoderMode == VideoEncoderMode.HARDWARE_ONLY)
        if (running) return "已经在跑"
        startEncoderForCodec(selected, support)
        return encoderStarted()
    }

    private fun encoderStarted(): String =
        "编码器启动：${width}x${height}@${fps} codec=$actualCodec encoder=${codec?.name} " +
            "hardware=$encoderHardwareAccelerated mode=$encoderMode"

    private fun startEncoderForCodec(selected: VideoCodec, support: HardwareVideoSupport? = null) {
        actualCodec = selected
        fun applyLowLatency(format: MediaFormat) {
            // 低延迟：实时优先级、无 B 帧、0 帧输入缓冲；静止 100ms 补发上一帧。
            runCatching { format.setInteger(MediaFormat.KEY_PRIORITY, 0) }
            runCatching { format.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0) }
            if (android.os.Build.VERSION.SDK_INT >= 30) {
                // KEY_LATENCY 是编码器期望帧延迟提示（0=最低），是否生效必须由输出格式核实。
                runCatching { format.setInteger(MediaFormat.KEY_LATENCY, 0) }
            }
        }
        fun surfaceFormat() = MediaFormat.createVideoFormat(selected.mime, width, height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
            setInteger(MediaFormat.KEY_FRAME_RATE, fps)
            // Surface 输入模式限制送入编码器的帧率，超限帧在编码前丢弃。
            setFloat(MediaFormat.KEY_MAX_FPS_TO_ENCODER, fps.toFloat())
            // 1 秒一个 IDR 会让每次换场景那 1 秒里多背一张大 I 帧，码率窗口容易顶穿 6.5Mbps；
            // 2 秒→4 秒进一步减少周期性 IDR（编码器/无线发送瞬时功耗和码率尖峰更少）。
            // 车机切源/断线恢复/隐藏屏恢复都会主动 requestSyncFrame，首帧和恢复速度不受影响。
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 4)
        }
        val format = surfaceFormat().apply {
            // The independent instrument sender paces output and may need to replace an
            // unsent keyframe immediately after a showUI options update.
            // 705：DeX 720P 用 High profile，同码率下比 Baseline 更省、更清晰；
            // 若车机解码器拒绝 High，startCodec 会退回不带 profile 的基础格式。
            setInteger(MediaFormat.KEY_PROFILE, if (selected == VideoCodec.HEVC) MediaCodecInfo.CodecProfileLevel.HEVCProfileMain else MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
            // Let MediaCodec choose the level required by the native size and frame rate.
            setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            setInteger(MediaFormat.KEY_PREPEND_HEADER_TO_SYNC_FRAMES, 1)
            // 705：告诉编码器按实际输出帧率实时工作，配合 CBR 稳住高帧率。
            runCatching { setInteger(MediaFormat.KEY_OPERATING_RATE, fps) }
            applyLowLatency(this)
            if (independentOutput == null) runCatching { setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, maxOf(100_000L, (1_000_000L + fps - 1) / fps)) }
        }
        val candidates = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.asSequence().filter { info ->
            val matchingMode = when (encoderMode) {
                VideoEncoderMode.SOFTWARE_ONLY -> info.isSoftwareOnly
                else -> info.isHardwareAccelerated && !info.isSoftwareOnly
            }
            if (!info.isEncoder || !matchingMode ||
                info.supportedTypes.none { it.equals(selected.mime, true) }) return@filter false
            runCatching {
                val caps = info.getCapabilitiesForType(selected.mime)
                val supportsHevc = selected != VideoCodec.HEVC ||
                    (caps.profileLevels.any { it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain } &&
                        caps.isFormatSupported(format))
                supportsHevc && caps.colorFormats.contains(MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface) &&
                    if (support == null) caps.videoCapabilities.areSizeAndRateSupported(width, height, fps.toDouble())
                    else VideoHardwareCapabilities.realtimeSupport(caps.videoCapabilities, width, height, fps) == support
            }.getOrDefault(false)
        }.map { it.name }
        if (encoderMode == VideoEncoderMode.PLATFORM) {
            val name = candidates.firstOrNull()
            val encoder = when {
                name != null -> MediaCodec.createByCodecName(name)
                selected == VideoCodec.HEVC -> error("no hardware HEVC Main Surface encoder for ${width}x${height}@$fps")
                else -> {
                    SpikeReport.add(tag, "硬件 AVC Surface 编码器不可用，PLATFORM 模式回退系统默认编码器")
                    MediaCodec.createEncoderByType(selected.mime)
                }
            }
            startCodec(encoder, selected, format, ::surfaceFormat)
            return
        }
        val names = candidates.toList()
        check(names.isNotEmpty()) { "no $encoderMode ${selected.mime} Surface encoder for ${width}x${height}@$fps" }
        VideoCodecPolicy.startFirstAvailable(names) { name ->
            startCodec(MediaCodec.createByCodecName(name), selected, format, ::surfaceFormat)
        }
    }

    private fun startCodec(encoder: MediaCodec, selected: VideoCodec, format: MediaFormat, surfaceFormat: () -> MediaFormat) {
        var enc = encoder
        codec = enc
        try {
            synchronized(lock) {
                csdFromConfig.reset()
                csdFromFormat.reset()
                frameAdmission.requireKeyFrame()
            }
            encoderHardwareAccelerated = runCatching { enc.codecInfo.isHardwareAccelerated }.getOrDefault(false)
            dynamicFps = fps
            lastFrameRateRequested = fps
            lastMeasuredOutputFps = 0.0
            lastMeasuredKbps = 0.0
            try {
                enc.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            } catch (t: Exception) {
                if (selected == VideoCodec.HEVC) throw t
                val name = enc.name
                SpikeReport.add(tag, "$name ${width}x${height}@$fps rejected (${t.message}); retry fresh AVC encoder with basic Surface format")
                enc.release()
                codec = null
                enc = MediaCodec.createByCodecName(name)
                codec = enc
                enc.configure(surfaceFormat(), null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
            val surface = enc.createInputSurface()
            inputSurface = surface
            // 把编码器输入面的帧率钉到配置值：设备/虚拟屏是 90Hz 时 Compose 会按 90 出帧，
            // 不钉要么被发送端丢帧成 45fps 抖动，要么 90~110fps 压垮 AirPlay 接收端。
            runCatching {
                surface.setFrameRate(
                    fps.toFloat(),
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ALWAYS,
                )
            }
            val ht = HandlerThread("dexcar-spike-enc")
            thread = ht
            ht.start()
            val handler = Handler(ht.looper)
            enc.setCallback(callback(selected), handler)
            enc.start()

            synchronized(lock) {
                codec = enc
                inputSurface = surface
                thread = ht
                outputStatistics.start(System.nanoTime(), pushing)
                running = true
            }

            // 先对齐画布，再出帧（send_config 由帧里的 SPS/PPS 触发）
            if (pushing) reportVideoSize()
            val msg = "编码器启动：${width}x${height}@${fps} ${bitrate / 1000}kbps " +
                "surface=${surface.isValid} encoder=${enc.name}"
            SpikeReport.add(tag, msg)
        } catch (error: Throwable) {
            stop()
            throw error
        }
    }

    fun stop() {
        val wasRunning = running
        running = false
        val output = synchronized(lock) {
            val now = System.nanoTime()
            outputStatistics.setActive(now, false)
            outputStatistics.total(now)
        }
        val retiredCodec = codec
        codec = null
        runCatching { retiredCodec?.stop() }
        runCatching { retiredCodec?.release() }
        runCatching { inputSurface?.release() }
        runCatching { thread?.quitSafely() }
        codec = null
        inputSurface = null
        thread = null

        if (!wasRunning) return
        SpikeReport.add(
            tag,
            "停止：frames=${output.frames} 推流时长=${"%.1f".format(output.seconds)}s 平均fps=${"%.1f".format(output.fps)} " +
                "总字节=${output.bytes} 延迟=${SpikeReport.stats(ring(latencies, latIdx))}µs " +
                "帧间隔=${SpikeReport.stats(ring(gaps, gapIdx))}µs",
        )
    }

    private fun ring(src: LongArray, idx: Int): LongArray {
        val n = minOf(idx, src.size)
        if (n <= 0) return LongArray(0)
        val out = LongArray(n)
        for (i in 0 until n) out[i] = src[(idx - n + i).mod(src.size)]
        return out
    }

    internal fun deliverEncodedFrame(payload: ByteArray, ptsUs: Long, encodedCodec: VideoCodec,
                                     trace: MainScreenFirstFrame? = null, engineToken: Long = videoEngineToken) {
        if (independentOutput != null) independentOutput.invoke(payload, ptsUs, encodedCodec)
        else {
            RustCoreBridge.nativePushVideoFrameWithCodec(payload, ptsUs, encodedCodec.wireId,
                trace?.id ?: 0L, engineToken)
        }
    }

    private fun callback(encodedCodec: VideoCodec) = object : MediaCodec.Callback() {
        override fun onInputBufferAvailable(codec: MediaCodec, index: Int) {
            // Surface 输入模式下不应出现；出现就还回去，别让编码器卡住输入队列
            runCatching { codec.getInputBuffer(index)?.clear() }
        }

        override fun onOutputBufferAvailable(codec: MediaCodec, index: Int, info: MediaCodec.BufferInfo) {
            val frameBinding = frameAdmission.binding
            val mapStats = mapProjectionStatistics
            val mapRun = mapStats?.currentRun
            var firstKey: FirstKeyLog? = null
            try {
                if (codec !== this@SpikeCaster.codec || fatalError.get() != null) return
                if (info.size > 0) {
                    val buf = codec.getOutputBuffer(index)
                    if (buf != null) {
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        // Account for map output before a buffer copy can straddle a session change.
                        val matchingProjectionSubmission = !config && mapStats != null && synchronized(lock) {
                            mapRun != null && codec === this@SpikeCaster.codec && pushing &&
                                mapProjectionStatistics === mapStats && mapStats.encodedFrame(mapRun, info.presentationTimeUs)
                        }
                        buf.position(info.offset)
                        buf.limit(info.offset + info.size)
                        val data = ByteArray(info.size)
                        buf.get(data)
                        if (config) {
                            synchronized(lock) { csdFromConfig.write(data) }
                            SpikeReport.add(tag, "codec-config ${data.size}B")
                        } else {
                            if (encodedFrameCount == 0L) firstEncodedAtMs = SystemClock.uptimeMillis()
                            encodedFrameCount++
                            if (!pushing) return
                            val key = info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0
                            val prefix = if (key) synchronized(lock) {
                                when {
                                    csdFromConfig.size() > 0 -> csdFromConfig.toByteArray()
                                    csdFromFormat.size() > 0 -> csdFromFormat.toByteArray()
                                    else -> null
                                }
                            } else {
                                null
                            }
                            val payload = if (prefix != null) prefix + data else data
                            val now = System.nanoTime()
                            // Never discard encoded reference frames. Rate limiting belongs before encoding.
                            synchronized(lock) {
                                if (codec === this@SpikeCaster.codec && pushing) {
                                    if (!frameAdmission.admit(frameBinding, key, info.presentationTimeUs)) {
                                        if (frameAdmission.takeReplacementSync(frameBinding, key, info.presentationTimeUs)) {
                                            requestSyncFrame()
                                        }
                                        return@synchronized
                                    }
                                    val trace = if (key && independentOutput == null) firstFrameTrace else null
                                    if (trace != null && !loggedTraceKey) {
                                        loggedTraceKey = true
                                        firstKey = FirstKeyLog(trace, info.presentationTimeUs, payload.size, SystemClock.uptimeMillis())
                                    }
                                    deliverEncodedFrame(payload, info.presentationTimeUs, encodedCodec, trace, frameBinding.engineToken)
                                    // Codec repeats are delivered output even when no new map composition produced them.
                                    if (mapProjectionStatistics === mapStats &&
                                        (mapStats == null || mapRun != null && mapStats.currentRun === mapRun)) {
                                        onFrame(info.presentationTimeUs, payload.size, now, matchingProjectionSubmission)
                                    }
                                }
                            }
                        }
                    }
                }
            } catch (t: Throwable) {
                SpikeReport.add(tag, "输出帧处理异常 ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                runCatching { codec.releaseOutputBuffer(index, false) }
                firstKey?.let { it.trace.log("encoder_key", "ptsUs=${it.ptsUs} bytes=${it.bytes} codec=$encodedCodec", it.uptimeMs) }
            }
        }

        override fun onOutputFormatChanged(codec: MediaCodec, format: MediaFormat) {
            if (codec !== this@SpikeCaster.codec || fatalError.get() != null) return
            SpikeReport.add(tag, "outputFormat: $format")
            fun intOrNull(key: String): Int? = runCatching {
                if (format.containsKey(key)) format.getInteger(key) else null
            }.getOrNull()
            fun floatOrNull(key: String): Float? = runCatching {
                if (format.containsKey(key)) format.getFloat(key) else null
            }.getOrNull()
            val latencyInOutput = runCatching {
                android.os.Build.VERSION.SDK_INT >= 30 && format.containsKey(MediaFormat.KEY_LATENCY)
            }.getOrDefault(false)
            val hardware = runCatching { codec.codecInfo.isHardwareAccelerated }.getOrNull()
            SpikeReport.add(tag, "encoder_meta hardware=$hardware " +
                "latency_requested=${android.os.Build.VERSION.SDK_INT >= 30} " +
                "latency_in_output=$latencyInOutput " +
                "latency=${if (latencyInOutput) intOrNull(MediaFormat.KEY_LATENCY) ?: "unreported" else "not_echoed"} " +
                "max_bframes=${intOrNull(MediaFormat.KEY_MAX_B_FRAMES) ?: "not_echoed"} " +
                "max_fps_to_encoder=${floatOrNull(MediaFormat.KEY_MAX_FPS_TO_ENCODER) ?: "not_echoed"} " +
                "operating_rate=${intOrNull(MediaFormat.KEY_OPERATING_RATE) ?: "not_echoed"}")
            synchronized(lock) { csdFromFormat.reset(); csdFromConfig.reset() }
            for (name in listOf("csd-0", "csd-1")) {
                val b = format.getByteBuffer(name) ?: continue
                val dup = b.duplicate()
                dup.position(0)
                val arr = ByteArray(dup.remaining())
                dup.get(arr)
                synchronized(lock) { csdFromFormat.write(arr) }
                SpikeReport.add(tag, "format $name=${arr.size}B")
            }
        }

        override fun onError(codec: MediaCodec, e: MediaCodec.CodecException) {
            if (codec !== this@SpikeCaster.codec) return
            val detail = "code=${e.errorCode} recoverable=${e.isRecoverable} " +
                "transient=${e.isTransient} diagnostic=${e.diagnosticInfo}"
            val first = fatalError.compareAndSet(null, detail)
            if (first) {
                SpikeReport.add(tag, "编码器错误: $detail；已标记失效，等待恢复管理器释放并重建编码器与输入 Surface")
            } else {
                SpikeReport.add(tag, "编码器错误（重复）: $detail")
            }
        }
    }

    private fun onFrame(ptsUs: Long, size: Int, nowNs: Long, matchingProjectionSubmission: Boolean) {
        var statsLine: String? = null
        synchronized(lock) {
            if (projectionTimestamps && !outputStatistics.acceptsPresentation(ptsUs, matchingProjectionSubmission)) return
            val latUs = nowNs / 1000 - ptsUs
            latencies[latIdx++ % latencies.size] = latUs
            if (!ptsUnitWarned && latUs < -1_000_000) {
                ptsUnitWarned = true
                SpikeReport.add(tag, "⚠ 延迟为负（${latUs}µs）——PTS 单位可能不是 µs，请检查")
            }
            if (lastPtsUs > 0 && ptsUs > lastPtsUs) {
                gaps[gapIdx++ % gaps.size] = ptsUs - lastPtsUs
            }
            lastPtsUs = ptsUs
            val period = outputStatistics.record(System.nanoTime(), size)
            if (period != null) {
                lastMeasuredOutputFps = period.fps
                lastMeasuredKbps = period.kbps
                lastMeasureAtMs = SystemClock.elapsedRealtime()
                val projection = if (projectionTimestamps) "engine=$videoEngineToken " else ""
                statsLine = "fps=${"%.1f".format(period.fps)} target_fps=$dynamicFps frames=${outputStatistics.frames} kbps=${period.kbps.toInt()} " +
                    "${projection}lat=${SpikeReport.stats(ring(latencies, latIdx))}µs " +
                    "gap=${SpikeReport.stats(ring(gaps, gapIdx))}µs"
            }
        }
        statsLine?.let { SpikeReport.add(tag, it) }
    }

    private fun resetOutputTiming() {
        lastMeasuredKbps = 0.0
        lastMeasureAtMs = 0L
        lastPtsUs = 0L
        latIdx = 0
        gapIdx = 0
        ptsUnitWarned = false
    }
}
