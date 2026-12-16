package io.github.q1029436821.dexcar.carui

import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.Display
import android.view.MotionEvent
import androidx.core.content.ContextCompat
import io.github.q1029436821.dexcar.core.PipelineDiagnostics
import io.github.q1029436821.dexcar.core.RustCoreBridge
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.settings.HardwareVideoSupport
import io.github.q1029436821.dexcar.settings.SettingsStore
import io.github.q1029436821.dexcar.settings.VideoEncodingPlan
import io.github.q1029436821.dexcar.settings.VideoEncodingSelection
import io.github.q1029436821.dexcar.settings.VideoHardwareCapabilities
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import io.github.q1029436821.dexcar.spike.SpikeCaster
import io.github.q1029436821.dexcar.spike.SpikeDisplay
import io.github.q1029436821.dexcar.spike.SpikeShell
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt

/**
 * P1：把自绘首页（[CarHomeActivity]）放到一块 1920×720 的副屏上，并用编码器采集推给车机。
 *
 * 与 S3 的差异：
 *  - 画面不是 `Presentation`，而是 **shell 启动的 Activity**（Compose 生命周期正常，
 *    和 P2 的 D2 托管同一套路径）；
 *  - 触摸不再走注入：Rust HID → [RustCoreBridge.TouchListener] → 直接 dispatch 给 D1 的 View 树。
 *
 * 依赖 P0 已提交的 spike 基础件（SpikeCaster 的编码器 / SpikeShell 建屏 / SpikeDisplay 启动）。
 */
object CarUiCaster {

    private const val TAG = "DexCar-CarUI"
    private var width = 1920
    private var height = 720
    @Volatile var plan = io.github.q1029436821.dexcar.settings.VideoEncodingPlan.fit(2560, 744)
        private set
    val DPI: Int get() = plan.densityDpi

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var touchListener: CastTouchListener? = null

    private var caster: SpikeCaster? = null
    private var encoderTargetFps = 0
    @Volatile private var displayId = -1
    @Volatile private var displayService: IBinder? = null
    private var dexWallpaper: DexWallpaperCompositor? = null
    @Volatile private var dexActive = false
    private var cpuLock: PowerManager.WakeLock? = null
    private var wakeRenewJob: kotlinx.coroutines.Job? = null
    private val wakeLockGuard = Any()

    @Volatile
    var running: Boolean = false
        private set
    @Volatile internal var videoEncoding: VideoEncodingSelection? = null
        private set

    val currentDisplayId: Int get() = displayId

    private val lifecycle = SessionResourceLifecycle()
    private enum class RecoveryResult { SKIPPED, FAILED, REBUILT }
    private data class ActivitySample(
        val displayId: Int, val sampledForMs: Long, val state: String,
        val map: MapPreview.ProjectionDisplay?, val mapState: String?,
    )
    internal class EncoderFallbackExhausted(cause: Exception?) : IllegalStateException("所有主屏编码档都无法启动", cause)

    @Volatile private var appCtx: Context? = null

    suspend fun start(context: Context, current: () -> Boolean = { true }): String {
        appCtx = context.applicationContext
        val ticket = lifecycle.ticket()
        return lifecycle.start(ticket, current, { stopLocked() }) {
            startLocked(context.applicationContext, ticket) { lifecycle.isCurrent(ticket) && current() }
        } ?: "会话已停止，取消界面启动"
    }

    /** Observe and recover the source owned by this engine. The native screen gate still controls video. */
    suspend fun monitor(context: Context, attempt: Long, engine: Long, current: () -> Boolean,
                        onVideoStatus: (VideoEncodingSelection?, Boolean) -> Unit) = coroutineScope {
        val app = context.applicationContext
        val ticket = lifecycle.ticket()
        fun active() = lifecycle.isCurrent(ticket) && current()
        suspend fun stopForRecovery(keepAudio: Boolean = false) {
            if (active()) onVideoStatus(null, false)
            stopLocked(keepAudio)
        }
        val power = app.getSystemService(PowerManager::class.java)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val displays = app.getSystemService(DisplayManager::class.java)
        val events = Channel<Pair<String, Long>>(Channel.BUFFERED)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                events.trySend(intent.action.orEmpty() to SystemClock.elapsedRealtime())
            }
        }
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val registered = runCatching {
            ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        }.onFailure { DexCarRepo.log("CARUI-LIFECYCLE: attempt=$attempt screen receiver unavailable: ${it.message}") }.isSuccess
        var event: Pair<String, Long>? = "monitor_start" to SystemClock.elapsedRealtime()
        var previous = ""
        var pending = false
        var retryAt = 0L
        var recovery: Deferred<RecoveryResult>? = null
        var frameRecovery = false
        val watchdog = CarUiFrameWatchdog()
        var lastSnapshot: PipelineDiagnostics? = null
        val snapshotAt = AtomicLong()
        fun videoOnline(pipeline: PipelineDiagnostics, now: Long): Boolean =
            pipeline.active && pipeline.screenOwned == true && pipeline.videoChannelReady &&
                pipeline.videoStream == "READY" && pipeline.tcpState == 1 &&
                (pipeline.tcpSampleAgeMs ?: Long.MAX_VALUE) <= 3_000 &&
                now - snapshotAt.get() <= 3_000
        fun log(message: String) = DexCarRepo.log(
            "CARUI-LIFECYCLE: attempt=$attempt engine=$engine elapsedMs=${SystemClock.elapsedRealtime()} " +
                "uptimeMs=${SystemClock.uptimeMillis()} $message")
        val activitySamples = Channel<ActivitySample>(Channel.CONFLATED)
        // The shell dump can outlive cancellation briefly. Keep its wait out of
        // the session monitor's child jobs so it cannot delay reconnect cleanup.
        val activityDiagnostics = scope.launch {
            for (sample in activitySamples) {
                fun currentDisplay() = isActive && active() && displayId == sample.displayId
                if (!currentDisplay()) continue
                fun logVisibility(event: String, describe: (Int) -> String) {
                    log("event=$event displayId=${sample.displayId} sampledForMs=${sample.sampledForMs} ${sample.state} ${describe(sample.displayId)}")
                    val map = sample.map?.takeIf { it === MapPreview.diagnosticDisplay() } ?: return
                    log("event=$event displayRole=map displayId=${map.id} sampledForMs=${sample.sampledForMs} ${sample.mapState} ${describe(map.id)}")
                }
                if (sample.map != null || SettingsStore.debugLogEnabled) {
                    val configuration = SpikeShell.status()
                    if (!currentDisplay()) continue
                    log("event=display_configuration sampledForMs=${sample.sampledForMs} $configuration")
                }
                val windows = ShizukuTools.exec("timeout 2 dumpsys window windows", timeoutMs = 2_500,
                    canStart = ::currentDisplay)
                if (!currentDisplay()) continue
                logVisibility("window_visibility") { id -> if (windows.ok) ProjectedActivityDiagnostics.describeWindow(windows.out, id)
                    else "topWindow=unknown queryExit=${windows.code}"
                }
                val result = ShizukuTools.exec("timeout 2 dumpsys activity -a activities", timeoutMs = 2_500,
                    canStart = ::currentDisplay)
                if (!currentDisplay()) continue
                logVisibility("activity_visibility") { id -> if (result.ok) ProjectedActivityDiagnostics.describe(result.out, id)
                    else "topActivity=unknown visibility=unknown queryExit=${result.code}"
                }
            }
        }
        var previousActivityState: String? = null
        var lastLockState: String? = null
        var lastMapMode: MapPresentation? = null
        var followUpFrameAt = 0L
        fun displayState(id: Int, display: Display?): String {
            val state = when (display?.state) {
                Display.STATE_ON -> "ON"
                Display.STATE_OFF -> "OFF"
                Display.STATE_DOZE -> "DOZE"
                Display.STATE_DOZE_SUSPEND -> "DOZE_SUSPEND"
                null -> if (id > 0) "REMOVED" else "NONE"
                else -> display.state.toString()
            }
            val flags = display?.let { "0x${it.flags.toString(16)}" } ?: "unknown"
            return "displayState=$state displayFlags=$flags"
        }
        fun mapMode(map: MapPreview.ProjectionDisplay) =
            if (MapController.fullscreenDisplayId == map.id) MapPresentation.FULLSCREEN else MapPresentation.CARD
        fun logMapFrame(map: MapPreview.ProjectionDisplay, reason: String, lockState: String) {
            if (map !== MapPreview.diagnosticDisplay()) return
            val mode = mapMode(map)
            val lastFrame = if (mode == MapPresentation.FULLSCREEN) MapController.lastFullscreenFrameAtMs else MapPreview.lastCardFrameAtMs()
            val age = lastFrame?.let { (SystemClock.uptimeMillis() - it).coerceAtLeast(0) }
            log("event=map_frame displayId=${map.id} reason=$reason mode=$mode " +
                "$lockState surfaceFrameAgeMs=${age ?: "unknown"}")
        }
        try {
            while (active()) {
                recovery?.takeIf { it.isCompleted }?.let {
                    val result = it.await()
                    val now = SystemClock.elapsedRealtime()
                    pending = !frameRecovery && result != RecoveryResult.REBUILT
                    retryAt = now + 5_000
                    if (frameRecovery && result != RecoveryResult.SKIPPED) {
                        watchdog.restartFinished(now, rebuilt = result == RecoveryResult.REBUILT)
                    } else if (result == RecoveryResult.REBUILT) {
                        watchdog.restarted(now)
                    }
                    recovery = null
                }
                val mainAlive = runCatching { Shizuku.pingBinder() }.getOrDefault(false)
                val userService = SpikeShell.userServiceBinder
                val id = displayId
                val display = displays?.getDisplay(id)
                val homeState = displayState(id, display)
                val pipeline = DexCarRepo.snapshots.value.pipeline
                val now = SystemClock.elapsedRealtime()
                if (pipeline !== lastSnapshot) {
                    if (lastSnapshot?.let { it.generation != pipeline.generation || it.rebuilds != pipeline.rebuilds } == true) {
                        watchdog.observe(now, false, pipeline.sourceUnits, pipeline.writtenFrames)
                    }
                    lastSnapshot = pipeline
                    snapshotAt.set(now)
                }
                val screenOwner = when (pipeline.screenOwned) {
                    true -> "phone"
                    false -> "receiver"
                    null -> "unknown"
                }
                val lockState = "interactive=${power?.isInteractive} locked=${keyguard?.isDeviceLocked} keyguard=${keyguard?.isKeyguardLocked}"
                val state = "$lockState shizukuMain=$mainAlive shizukuUser=${userService != null} " +
                    "displayId=$id $homeState screenOwner=$screenOwner video=${pipeline.videoStream}"
                if (event != null || state != previous) {
                    log("event=${event?.first ?: "state_changed"} eventElapsedMs=${event?.second ?: SystemClock.elapsedRealtime()} $state")
                    previous = state
                }
                val activityState = "$lockState $homeState"
                val map = if (SettingsStore.debugLogEnabled) MapPreview.diagnosticDisplay() else null
                val mode = map?.let(::mapMode)
                val mapState = map?.let { "$lockState mode=$mode ${displayState(it.id, displays?.getDisplay(it.id))}" }
                val activityKey = "$id $mainAlive $activityState map=${map?.id} $mapState"
                if (activityKey != previousActivityState) {
                    previousActivityState = activityKey
                    if (mainAlive && id > 0) activitySamples.trySend(ActivitySample(id, now, activityState, map, mapState))
                }
                if (lockState != lastLockState || mode != lastMapMode) {
                    followUpFrameAt = 0L
                    if (lastLockState != null && map != null) {
                        logMapFrame(map, if (lockState != lastLockState) "lock_changed" else "map_mode_changed", lockState)
                        followUpFrameAt = now + 2_000
                    }
                    lastLockState = lockState
                    lastMapMode = mode
                } else if (followUpFrameAt != 0L && now >= followUpFrameAt) {
                    followUpFrameAt = 0L
                    if (map != null) logMapFrame(map, "follow_up", lockState)
                }
                val originalService = displayService
                if (recovery == null && originalService != null &&
                    (originalService !== userService || (displays != null && id > 0 && display == null))) {
                    pending = true
                }
                val online = videoOnline(pipeline, now)
                val stalled = watchdog.observe(now, running && recovery == null && online,
                    pipeline.sourceUnits, pipeline.writtenFrames)
                val retryFrame = !running && online && watchdog.shouldRetry(now)
                if ((pending || stalled || retryFrame) && recovery == null && mainAlive && now >= retryAt) {
                    val stalledSource = !pending
                    frameRecovery = stalledSource
                    recovery = async {
                        var frameRestartStarted = false
                        try {
                            if (!active()) return@async RecoveryResult.SKIPPED
                            if (!ShizukuTools.isReady) {
                                return@async if (retryFrame) RecoveryResult.FAILED else RecoveryResult.SKIPPED
                            }
                            val bind = SpikeShell.connect(app)
                            if (!active()) return@async RecoveryResult.SKIPPED
                            if (SpikeShell.userServiceBinder == null) {
                                log("recovery waiting for user service bind=$bind")
                                return@async if (retryFrame) RecoveryResult.FAILED else RecoveryResult.SKIPPED
                            }
                            val result = if (stalledSource) {
                                lifecycle.start(ticket, ::active, { stopForRecovery(keepAudio = true) }) {
                                    val latest = DexCarRepo.snapshots.value.pipeline
                                    val checkedAt = SystemClock.elapsedRealtime()
                                    if (running == retryFrame || displayId != id || !videoOnline(latest, checkedAt) ||
                                        latest.generation != pipeline.generation ||
                                        latest.rebuilds != pipeline.rebuilds ||
                                        latest.sourceUnits != pipeline.sourceUnits) return@start null
                                    frameRestartStarted = true
                                    log("recovery rebuilding source reason=frame_stall retry=$retryFrame oldDisplayId=$id sourceUnits=${latest.sourceUnits} writtenFrames=${latest.writtenFrames}")
                                    stopForRecovery(keepAudio = true)
                                    startLocked(app, ticket, keepAudio = true, current = ::active)
                                }
                            } else {
                                log("recovery rebuilding source oldDisplayId=$id")
                                lifecycle.restart(ticket, ::active, { stopForRecovery() }) {
                                    startLocked(app, ticket, current = ::active)
                                }
                            }
                            val rebuilt = result != null && running
                            if (rebuilt && active()) onVideoStatus(videoEncoding, false)
                            if (active()) log("recovery rebuilt=$rebuilt displayId=$displayId result=$result")
                            when {
                                rebuilt -> RecoveryResult.REBUILT
                                frameRestartStarted || !stalledSource -> RecoveryResult.FAILED
                                else -> RecoveryResult.SKIPPED
                            }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (error: Exception) {
                            if (error is EncoderFallbackExhausted && active()) onVideoStatus(null, true)
                            if (active()) log("recovery failed: ${error.message}")
                            if (frameRestartStarted || retryFrame || !stalledSource) RecoveryResult.FAILED else RecoveryResult.SKIPPED
                        }
                    }
                }
                event = withTimeoutOrNull(500) { events.receive() }
            }
        } finally {
            activityDiagnostics.cancel()
            activitySamples.close()
            recovery?.cancel()
            if (registered) app.unregisterReceiver(receiver)
        }
    }

    private suspend fun startLocked(context: Context, ticket: Long, keepAudio: Boolean = false, current: () -> Boolean): String {
        val desiredCodec = SettingsStore.preferredVideoCodec
        val configuredFps = SettingsStore.videoFps
        val dex = SettingsStore.dexMode
        // 车机自适应：分辨率优先跟随车机 /info 声明（或上次成功连接的画布），
        // 其次是用户在设置里显式选择的档位；不再按车型写死 720P/60Hz。
        val dexRefresh = SettingsStore.dexRefresh
        val dexFpsCap = 120
        // 车机声明了最大帧率就跟随声明；否则按用户设置（自适应/60/30）与上限裁剪。
        val declaredMaxFps = SettingsStore.receiverMaxFps
        val dexFps = (if (dexRefresh >= 120) {
            declaredMaxFps ?: dexFpsCap
        } else minOf(dexRefresh, declaredMaxFps ?: dexRefresh)).coerceAtMost(dexFpsCap)
        val refreshHz = if (dex) dexFps else 60
        val requested = if (dex) {
            val w = SettingsStore.videoWidth.coerceIn(1280, 3840)
            val h = SettingsStore.videoHeight.coerceIn(720, 2160)
            // 逻辑密度随画布宽度自适应（约 1920 宽对应 420dpi，1280 宽对应 280dpi，
            // 2560 宽对应 560dpi），保证不同尺寸车机上的文字与控件观感一致。
            val dpi = (w * 420.0 / 1920).roundToInt().coerceIn(160, 560)
            VideoEncodingPlan.fit(w, h, dexFps, maxFps = 120).copy(densityDpi = dpi)
        } else SettingsStore.encodingPlan
        val limited = SettingsStore.receiverMaxFps != null
        if (running && (caster?.preferredCodec != desiredCodec || encoderTargetFps != requested.fps ||
                caster?.receiverRateLimited != limited)) {
            DexCarRepo.log("CARUI: rebuilding home/map encoders codec=$desiredCodec target_fps=${requested.fps}")
            stopLocked(keepAudio)
        }
        if (running) {
            // A new native engine needs the touch callback and source dimensions again.
            installTouchListener()
            if (!keepAudio) CarAudioCapture.start(context)
            // 引擎重连会新建一个 encoder_size（初始值来自设置，可能是 2560x744）；
            // 画面尺寸必须重新上报，否则 Rust 触摸坐标按 2560x744 缩放，D1/D2 上点不动。
            runCatching { RustCoreBridge.nativeSetVideoSize(width, height) }
            if (MapController.mapActive) MapController.refreshVideoSize()
            scope.launch {
                kotlinx.coroutines.delay(900)
                if (!current()) return@launch
                runCatching { RustCoreBridge.nativeSetVideoSize(width, height) }
                if (MapController.mapActive) MapController.refreshVideoSize()
            }
            return "已经在跑（display=$displayId，已重新上报 ${width}x$height）"
        }
        var lastError: Exception? = null
        var encoder = ""
        var realtimeGuaranteed = false
        var chosenBitrate = 0
        for ((candidate, codec, mode, support) in requested.encoderAttempts(desiredCodec, VideoHardwareCapabilities::encoderSupport)) {
            if (!current()) return "会话已停止，取消编码启动"
            val encodeBitrate = if (dex) {
                // 705：720P 原生屏 60fps 给 10M、30fps 给 8M；更高分辨率按像素估算。
                val pixels = candidate.width.toLong() * candidate.height
                if (pixels <= 1280L * 720L) {
                    if (candidate.fps >= 50) 10_000_000 else 8_000_000
                } else {
                    (pixels * candidate.fps / 10).coerceIn(8_000_000L, 40_000_000L).toInt()
                }
            } else candidate.bitrate
            chosenBitrate = encodeBitrate
            val next = SpikeCaster(width = candidate.width, height = candidate.height, fps = candidate.fps,
                bitrate = encodeBitrate, tag = TAG, preferredCodec = desiredCodec, receiverRateLimited = limited,
                encoderMode = mode)
            try {
                encoder = if (support == null) next.startEncoder() else next.startHardwareEncoder(codec, support)
            } catch (e: Exception) {
                next.stop()
                lastError = e
                DexCarRepo.log("CARUI: encoder rejected ${candidate.width}x${candidate.height}@${candidate.fps} mode=$mode codec=$codec support=$support error=${e.message}")
                continue
            }
            caster = next
            realtimeGuaranteed = support == HardwareVideoSupport.GUARANTEED
            encoderTargetFps = requested.fps
            plan = candidate
            width = candidate.width
            height = candidate.height
            break
        }
        val c = caster ?: throw EncoderFallbackExhausted(lastError)
        DexCarRepo.log("CARUI: dex=$dex refresh=${refreshHz}Hz requested=${requested.width}x${requested.height}@${requested.fps} stream=${width}x${height}@${plan.fps} requested_fps=${SettingsStore.videoFps} declared_max_fps=${SettingsStore.receiverMaxFps} effective_fps=${requested.fps} encoder_fps=${plan.fps} dpi=$DPI bitrate=$chosenBitrate $encoder")
        val surface = c.encoderSurface ?: run {
            c.stop()
            caster = null
            return "编码器没有 InputSurface"
        }
        val bind = SpikeShell.connect(context)
        val boundService = SpikeShell.userServiceBinder
        if (!current() || boundService == null) {
            c.stop()
            caster = null
            return "shell 建屏取消（bind=$bind）"
        }
        if (!dex) {
            // Reclaim dead encoder displays without destroying the retained navigation task.
            MapPreview.init(context)
            MapPreview.prepareProjection(ticket)
        }
        var displaySurface = surface
        if (dex) {
            val wallpaper = DexWallpaperCompositor.loadWallpaper(context)
            DexCarRepo.log(
                "DEX: 壁纸加载 path=${CarUiSettings.dexWallpaperPath} ok=${wallpaper != null}",
            )
            if (wallpaper != null) {
                val compositor = DexWallpaperCompositor.create(surface, width, height)
                if (compositor != null) {
                    compositor.setWallpaper(wallpaper)
                    dexWallpaper = compositor
                    displaySurface = compositor.surface
                    DexCarRepo.log("DEX: 壁纸合成已接入 ${width}x$height path=${CarUiSettings.dexWallpaperPath}")
                } else {
                    DexCarRepo.log("DEX: 壁纸合成不可用，回退直连编码器")
                }
            }
        }
        val created = SpikeShell.createDisplay(
            displaySurface, width, height, DPI,
            if (dex) SpikeShell.DEX_PUBLIC_FLAG else 0,
            if (dex) "dexcar-dex" else "dexcar-d1",
            refreshHz = refreshHz,
        )
        val id = Regex("id=(\\d+)").find(created)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        if (id <= 0) {
            release("dex wallpaper") { dexWallpaper?.release(); dexWallpaper = null }
            c.stop()
            caster = null
            return "shell 建屏失败: $created（bind=$bind）"
        }
        displayId = id
        displayService = boundService
        dexActive = dex
        if (dex) {
            // 上次崩溃/被杀进程可能没来得及还原系统设置，这里先按日志兜一次。
            runCatching { DexSettingsJournal.restoreStale() }
                .onSuccess { r -> DexCarRepo.log("DEX: 旧记录处理结果=$r") }
            DexScreen.enter()
        }
        val launch = if (dex) {
            val prepared = DexDisplay.prepare(id)
            DexCarRepo.log("DEX: display=$id ${width}x${height} dpi=$DPI refresh=${refreshHz}Hz bitrate=$chosenBitrate prepare=$prepared")
            // 不因为 wm/settings 的单项失败就拆掉编码器；DeX 是否真的起来由实车画面判断。
            prepared
        } else {
            val component = "io.github.q1029436821.dexcar/" + CarHomeActivity::class.java.name
            SpikeDisplay.amStartComponentOnDisplay(id, component, clearTask = false)
        }
        if (!dex && !launch.contains(" → exit=0 ")) {
            stopLocked(keepAudio)
            return "首页启动失败：$launch"
        }
        if (dex) {
            // 桌面状态守护：从任务栏点应用、或按返回回到桌面时同步“桌面是否在前”。
            // 壁纸透出（黑底 key）和桌面双击/长按右键都依赖这个状态。
            // `am stack list` 输出很小，2s 一次开销可以接受。
            scope.launch {
                var lastPkg: String? = null
                var geo: Triple<Int, Int, Int>? = null
                val fittedAt = HashMap<Int, Long>()
                while (running && displayId == id) {
                    val task = runCatching { DexWindowControl.topTaskFast(id) }.getOrNull()
                    if (task != null) {
                        val pkg = task.packageName
                        if (pkg != lastPkg) {
                            lastPkg = pkg
                            val desktop = pkg == "com.sec.android.app.launcher"
                            DexOverlayState.setDesktopVisible(desktop)
                            DexCarRepo.log("DEX: 副屏最上层=$pkg desktop=$desktop")
                        }
                        if (pkg != "com.sec.android.app.launcher") {
                            if (geo == null) geo = runCatching { DexWindowControl.geometry(context, id) }.getOrNull()
                            geo?.let { g ->
                                val now = android.os.SystemClock.uptimeMillis()
                                val first = fittedAt[task.taskId]
                                val allowGrow = first == null || now - first < 2_000
                                if (first == null) fittedAt[task.taskId] = now
                                runCatching { DexWindowControl.fitTask(task, g.first, g.second, g.third, allowGrow) }
                                    .getOrNull()?.let { DexCarRepo.log("DEX: $it") }
                            }
                        }
                    }
                    kotlinx.coroutines.delay(400)
                }
            }
        }
        installTouchListener()
        if (!dex) MapController.init(context, c)

        // 会话期 CPU 常醒 + 虚拟屏独立显示组：锁屏/息屏后车机 UI 仍保持 60fps，
        // 这是防冻结的关键，不能再删。
        runCatching {
            cpuLock = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "dexcar:carui-cpu")
                ?.apply {
                    setReferenceCounted(false)
                    acquire(2 * 60 * 60 * 1000L)
                }
        }

        videoEncoding = VideoEncodingSelection(requested, plan, c.encoderMode, configuredFps, realtimeGuaranteed)
        running = true
        if (!keepAudio) CarAudioCapture.start(context)
        // 引擎刚起时 nativeSetVideoSize 可能落在 ENGINE 句柄安装之前；延迟补报一次
        scope.launch {
            kotlinx.coroutines.delay(900)
            if (!current()) return@launch
            runCatching { RustCoreBridge.nativeSetVideoSize(width, height) }
            if (MapController.mapActive) MapController.refreshVideoSize()
        }
        // 原来的 acquire(2h) 一过就静默失效，长途驾驶后半程没有常醒锁。
        // 续期任务绑定本次会话（代次=displayId），断开/重连时先取消旧任务，避免多份协程并存。
        wakeRenewJob?.cancel()
        val renewGen = id
        wakeRenewJob = scope.launch {
            while (running && displayId == renewGen) {
                kotlinx.coroutines.delay(25 * 60 * 1000L)
                if (!running || displayId != renewGen) break
                val result = runCatching {
                    synchronized(wakeLockGuard) {
                        val lock = cpuLock
                        if (lock == null) "no-lock" else {
                            if (lock.isHeld) lock.release()
                            lock.acquire(2 * 60 * 60 * 1000L)
                            "ok"
                        }
                    }
                }.getOrElse { "err:${it.message}" }
                DexCarRepo.log("CARUI: 常醒锁续期 display=$renewGen result=$result")
            }
        }

        val msg = "启动 ok display=$id | ${width}x${height} | $encoder | bind=$bind | create=$created | launch=$launch"
        DexCarRepo.log("CARUI: $msg")
        return msg
    }

    fun requestKeyFrame() {
        main.post {
            if (MapController.mapActive) MapController.requestKeyFrame()
            else caster?.requestSyncFrame()
        }
    }

    internal fun onConsoleKey(key: CarConsoleKey) {
        val receiver = CarReceiverUi.state.value
        if (!running || (receiver.allowsFocusTransfer && receiver.phoneFocus == false)) return
        val target = if (MapController.mapActive) {
            if (key == CarConsoleKey.BACK) {
                MapController.requestExit()
                return
            }
            if (MapController.overlayKey(key) || CarReceiverUi.state.value.limits.blockMapApp) return
            MapController.fullscreenDisplayId
        } else displayId
        if (target <= 0) return
        val result = SpikeShell.consoleKey(target, key.keyCode, key.metaState)
        if (result != "OK") DexCarRepo.log("CARUI: console input $key display=$target $result")
    }

    /**
     * Install the input callback for the currently owned display. Lifecycle changes
     * serialize listener installation with old-display teardown.
     */
    private fun installTouchListener() {
        touchListener?.retire()
        val next = CastTouchListener()
        touchListener = next
        RustCoreBridge.setTouchListener(next)
    }

    private class CastTouchListener : RustCoreBridge.TouchListener {
        @Volatile private var retired = false
        private val gesture = CarTouchGesture()
        @Volatile private var dexDisplay = 0
        @Volatile private var dexDensity = 0f

        private fun taskbarPx(): Int {
            if (dexDensity <= 0f) {
                val dm = appCtx?.getSystemService(android.hardware.display.DisplayManager::class.java)
                val metrics = android.util.DisplayMetrics()
                dm?.getDisplay(displayId)?.getRealMetrics(metrics)
                dexDensity = if (metrics.density > 0f) metrics.density else 1.75f
            }
            return (56 * dexDensity).toInt()
        }

        private fun inTaskbar(y: Int): Boolean = height > 0 && y >= height - taskbarPx() - 6

        /** 触摸判定在 DexTouchStateMachine，动作执行与注入结果校验在 DexTouchController。 */
        private val dexInput = object : DexInputExecutor<CarTouchFrame> {
            override fun touch(target: Int, frame: CarTouchFrame, downTime: Long): Boolean {
                val now = SystemClock.uptimeMillis()
                // 一次手势的 DOWN/MOVE/UP 必须共用同一个 downTime，否则系统会把手势拆开，
                // 拖动、长按、滚动都会出问题。
                val event = frame.obtain(downTime, now)
                return try {
                    val result = SpikeShell.touchEvent(target, event)
                    if (result != "OK") DexCarRepo.log("DEX: touch display=$target $result")
                    result == "OK"
                } finally {
                    event.recycle()
                }
            }

            override fun syntheticDown(target: Int, x: Int, y: Int, downTime: Long): Boolean {
                val r = runCatching { SpikeShell.motion(target, 0, x, y, downTime) }.getOrNull()
                if (r != "OK") DexCarRepo.log("DEX: syntheticDown display=$target at=$x,$y result=$r")
                return r == "OK"
            }

            override fun mouseClick(target: Int, x: Int, y: Int, double: Boolean) {
                scope.launch {
                    // 一次触摸只发一次左键。双击的第一次点击在上一次 UP 时已经发出去了，
                    // 这里再补两次就会变成“一次双击 = 三次点击”（旧版本的 bug）。
                    val result = SpikeShell.mouseClick(target, x, y)
                    if (double) {
                        DexCarRepo.log("DEX: doubleClick(second) display=$target at=$x,$y result=$result")
                    } else {
                        DexCarRepo.log("DEX: mouseClick display=$target at=$x,$y result=$result")
                    }
                }
            }

            override fun taskbarTap(target: Int, x: Int, y: Int) {
                scope.launch {
                    val r = runCatching {
                        io.github.q1029436821.dexcar.shizuku.ShizukuTools.exec("input -d $target tap $x $y", 3_000).out
                    }.getOrNull()
                    DexCarRepo.log("DEX: taskbar tap display=$target at=$x,$y out=${r?.take(60)}")
                }
            }

            override fun mouseHover(target: Int, x: Int, y: Int): Boolean {
                val r = SpikeShell.mouseHover(target, x, y)
                if (r != "OK") DexCarRepo.log("DEX: mouseHover display=$target at=$x,$y result=$r")
                return r == "OK"
            }

            override fun secondaryClickButton(target: Int, x: Int, y: Int): Boolean {
                val r = SpikeShell.secondaryClickButton(target, x, y)
                if (r != "OK") DexCarRepo.log("DEX: secondaryClickButton display=$target at=$x,$y result=$r")
                return r == "OK"
            }
        }

        private val dexLongPress: Runnable = Runnable {
            if (retired || !running) return@Runnable
            val target = dexDisplay
            if (target <= 0 || displayId != target) return@Runnable
            dexTouch.onLongPressTimer()
        }

        private val dexTouch: DexTouchController<CarTouchFrame> = DexTouchController(
            executor = dexInput,
            scope = scope,
            post = { block -> main.post { block() } },
            isTargetActive = { target -> !retired && running && displayId == target },
            scheduleLongPress = { main.postDelayed(dexLongPress, DexTouchStateMachine.LONG_PRESS_DELAY_MS) },
            cancelLongPress = { main.removeCallbacks(dexLongPress) },
            log = { DexCarRepo.log(it) },
        )

        override fun onTouchFrame(engineGeneration: Long, screenGrant: Long, action: Int, pointers: IntArray) {
            val frame = CarTouchFrame.fromNative(action, pointers) ?: return
            val page = MapController.touchPageStamp()
            val grant = CarTouchGesture.Grant(engineGeneration, screenGrant)
            fun grantCurrent() = !retired && RustCoreBridge.nativeTouchGrantCurrent(engineGeneration, screenGrant)
            main.post {
                if (retired) return@post
                if (SettingsStore.dexMode) {
                    handleDexFrame(frame, ::grantCurrent)
                    return@post
                }
                gesture.dispatch(frame, grant, grantCurrent() && MapController.touchPageStamp() == page) {
                    targetForDown(page, ::grantCurrent)
                }
            }
        }

        private fun handleDexFrame(frame: CarTouchFrame, current: () -> Boolean) {
            val target = displayId
            if (target <= 0 || !running || !current()) return
            if (frame.masked == MotionEvent.ACTION_DOWN) dexDisplay = target
            val event = DexTouchStateMachine.Event(
                action = frame.masked,
                pointerCount = frame.pointerCount,
                x = frame.x,
                y = frame.y,
                time = SystemClock.uptimeMillis(),
                desktopVisible = DexOverlayState.desktopVisible,
                inTaskbar = inTaskbar(frame.y),
                overlayContains = DexOverlayState.contains(frame.x.toFloat(), frame.y.toFloat()),
            )
            dexTouch.onFrame(target, event, frame)
        }

        fun retire() {
            // 退役标记与主线程的「右键最终校验 + 注入」共用同一把生命周期锁（dexTouch.markRetired）：
            // retire 先拿到锁 → retired 先置位，随后主线程任务校验必失败、不注入；
            // 主线程任务先拿到锁 → 注入完整结束后 retire 才置位。不会出现校验通过后却在注入前被置位的中间态。
            // 状态机只能在主线程修改，所以 reset 也投递到主线程，与 onFrame/长按任务保持同一串行边界。
            dexTouch.markRetired {
                retired = true
                main.removeCallbacks(dexLongPress)
                main.post { dexTouch.reset() }
                main.post { gesture.cancel() }
            }
        }

        fun cancelGesture() = gesture.cancel()

        private fun targetForDown(page: CarTouchPage.Stamp, grantCurrent: () -> Boolean): CarTouchGesture.Target? {
            if (SettingsStore.dexMode) {
                val targetDisplay = displayId
                if (targetDisplay <= 0) return null
                return CarTouchGesture.Target(
                    isCurrent = { !retired && running && displayId == targetDisplay },
                    send = { frame ->
                        val now = SystemClock.uptimeMillis()
                        val event = frame.obtain(now, now)
                        try {
                            val result = SpikeShell.touchEvent(targetDisplay, event)
                            if (result != "OK") DexCarRepo.log("DEX: touch display=$targetDisplay $result")
                        } finally {
                            event.recycle()
                        }
                    },
                )
            }
            if (CarReceiverUi.state.value.screenOwned == false) return null
            fun samePage() = MapController.touchPageStamp() == page
            if (page.map) {
                if (!MapController.fullscreenInputActive) return null
                val mapDisplay = MapController.fullscreenDisplayId.takeIf { it > 0 } ?: return null
                fun sameMap() = samePage() && MapController.fullscreenInputActive &&
                    mapDisplay == MapController.fullscreenDisplayId
                return CarTouchGesture.Target(
                    isCurrent = { sameMap() && CarReceiverUi.state.value.screenOwned != false },
                    send = { MapController.onTouch(it, page, grantCurrent) },
                    cancel = { frame ->
                        if (sameMap()) MapController.onTouch(frame, page, grantCurrent)
                        else MapController.cancelFullscreenTouch(page)
                    },
                )
            }
            val activity = CarHomeActivity.instance?.takeIf { it.display?.displayId == displayId } ?: return null
            return CarTouchGesture.Target(
                isCurrent = {
                    activity === CarHomeActivity.instance && samePage() &&
                        activity.display?.displayId == displayId && CarReceiverUi.state.value.screenOwned != false
                },
                send = activity::dispatchCarTouch,
            )
        }
    }

    /** The home layout changes on the main thread. Fullscreen map gestures use their own page. */
    internal fun cancelHomeLayoutTouches() {
        if (!MapController.invalidateHomeLayoutTouch()) return
        touchListener?.cancelGesture()
        MapPreview.cancelRetiredCardGesture()
    }

    /** Retire synchronously; all cleanup stays off the UI thread. */
    fun stopAsync(routeInProgress: (() -> Boolean?)? = null) {
        val retired = lifecycle.retire()
        val idleDisplay = if (running && routeInProgress != null)
            MapPreview.idleDisplayAtDisconnect(retired - 1, routeInProgress) else null
        scope.launch { lifecycle.stop(retired) { stopLocked(idleDisplay = idleDisplay) } }
    }

    private inline fun release(resource: String, block: () -> Unit) {
        runCatching(block).onFailure { DexCarRepo.log("CARUI: 释放 $resource 失败 ${it.message}") }
    }

    private suspend fun stopLocked(keepAudio: Boolean = false, idleDisplay: MapPreview.ProjectionDisplay? = null) {
        if (!keepAudio) release("audio") { CarAudioCapture.stop() }
        if (!running && displayId < 0 && caster == null) return
        if (dexActive) {
            runCatching { DexScreen.exit() }
                .onFailure { DexCarRepo.log("DEX: 恢复屏幕亮度失败 ${it.message}") }
            runCatching { DexDisplay.restore() }
                .onFailure { DexCarRepo.log("DEX: 恢复系统设置失败 ${it.message}") }
            dexActive = false
        }
        // Await surface detachment before destroying encoders; keep the map/navigation alive.
        release("map") { MapController.stop() }
        release("touch") {
            touchListener?.retire()
            touchListener = null
            RustCoreBridge.setTouchListener(null)
        }
        if (displayId > 0) release("display") { SpikeShell.releaseDisplay(displayId) }
        release("dex wallpaper") {
            dexWallpaper?.release()
            dexWallpaper = null
        }
        if (idleDisplay != null && displayService != null && displayService == SpikeShell.userServiceBinder)
            release("parked displays") {
                MapPreview.parkAfterProjection(idleDisplay) { lifecycle.isCurrent(idleDisplay.ticket + 1) }
            }
        displayId = -1
        displayService = null
        release("encoder") { caster?.stop() }
        caster = null
        running = false
        videoEncoding = null

        // 先等续期协程真正结束，再释放锁：否则它可能刚通过代次检查、在 release 之后又 acquire 回来。
        val job = wakeRenewJob
        wakeRenewJob = null
        job?.cancel()
        job?.join()
        release("wake lock") {
            synchronized(wakeLockGuard) {
                cpuLock?.takeIf { it.isHeld }?.release()
                cpuLock = null
            }
        }
        DexCarRepo.log("CARUI: 投屏已停止（地图任务与导航保留，首页显示/编码器已释放）")
    }

    /** Source changes explicitly relinquish the self-drawn map instead of retaining two navigators. */
    suspend fun releaseForCarWith() {
        val retired = lifecycle.retire()
        lifecycle.stop(retired) {
            stopLocked()
            MapPreview.release()
        }
    }
}
