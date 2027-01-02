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
import io.github.q1029436821.dexcar.core.MainScreenFirstFrame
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
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * The self-rendered home uses the isolated shell display or an app-owned private display.
 * Home touch events go directly to its views. The separate map display continues to use shell input.
 */
object CarUiCaster {

    private const val TAG = "DexCar-CarUI"
    private const val IDLE_STREAM_FPS = 10
    private const val LOW_POWER_STREAM_FPS = DexStreamPolicy.LOW_POWER_MAX_FPS
    private const val INTERACTION_HOLD_MS = 2_000L
    private const val CONTENT_HOLD_MS = 1_200L
    private const val IDLE_CONFIRM_MS = 1_200L
    private const val DOWNGRADE_COOLDOWN_MS = 1_800L
    private const val FPS_VERIFY_DELAY_MS = 3_000L
    private const val WAKE_POWER_GRACE_MS = 3_000L
    /** 首次等待车机主屏授权期间不降编码档，避免授权到达时多一次编码器重配置影响首帧。 */
    private const val SCREEN_RELEASE_GRACE_MS = 8_000L
    private var width = 1920
    private var height = 720
    @Volatile var plan = io.github.q1029436821.dexcar.settings.VideoEncodingPlan.fit(2560, 744)
        private set
    val DPI: Int get() = plan.densityDpi

    private val main = Handler(Looper.getMainLooper())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    @Volatile private var touchListener: CastTouchListener? = null

    private var caster: SpikeCaster? = null
    @Volatile private var displayId = -1
    private var shellHomeDisplayId = -1
    /** 0.3.0.45 建屏直连编码器后壁纸合成层被漏接；这里把它垫回 DeX 画面下面。 */
    @Volatile private var dexWallpaper: DexWallpaperCompositor? = null
    @Volatile private var privateHome: CarHomePresentation? = null
    private var privateFallbackTicket = -1L
    @Volatile private var displayService: IBinder? = null
    private var cpuLock: PowerManager.WakeLock? = null
    private val physicalPanelPolicy = PhysicalPanelPolicy()
    @Volatile private var dexActive = false
    /** 当前 DeX 会话是否运行在系统 OVERLAY 显示 + 镜像方案上（原生任务栏/多任务/通知栏可直通鼠标注入）。 */
    @Volatile private var dexOverlayNative = false
    /**
     * OVERLAY 原生模式下打开多任务中心前的前台应用组件（pkg/activity）。
     * 全屏 Task Switcher 内容区不响应注入输入、任务栏 Recents 再点只会重新顶开，
     * 宿主关闭多任务时用它把原应用 reorder-to-front 拉回，等效原生"再点一次回到应用"。
     */
    @Volatile private var lastDexBackAt = 0L
    @Volatile private var lastDexTouchAt = 0L
    /** 本会话实测的三星 DeX 任务栏高度（px），供底部任务栏触摸区判定。 */
    @Volatile private var dexTaskbarHeight = 0
    @Volatile private var streamFpsPolicy: AdaptiveRefreshPolicy? = null
    @Volatile private var fpsDynamicUnsupported = false
    @Volatile private var fpsIdleDisabled = false
    @Volatile private var fpsAppliedLowPower = false
    @Volatile private var fpsLastTarget = 0
    @Volatile private var fpsLastVerifyUpdateAt = 0L
    @Volatile private var fpsLastVerifyTarget = 0
    /** 当前编码器会话启动时的码率（ABR 恢复上限；新会话/重建重置）。 */
    @Volatile private var streamInitialBitrate = 0
    /** 当前编码器会话的目标码率（ABR 运行期调整时同步更新；新会话/重建重置）。 */
    @Volatile private var streamBitrate = 0
    @Volatile private var monitorWake: (() -> Unit)? = null
    private var wakeRenewJob: kotlinx.coroutines.Job? = null
    private val wakeLockGuard = Any()
    @Volatile private var appCtx: Context? = null
    /** 锁屏任务栏点击后挂起的任务：解锁稳定后由 watchDexDesktop 恢复，避免锁屏期间 WMS relayout 损坏全屏任务。 */
    @Volatile private var pendingLockLaunch: DexWindowControl.DeckTask? = null
    @Volatile private var independentFrameSink: ((ByteArray, Long, Int) -> Unit)? = null
    @Volatile private var independentPageChanged: (() -> Unit)? = null
    private val yadeaTouchGesture = CarTouchGesture()
    @Volatile private var independentAudioSink: ((ShortArray, Int, Int) -> Unit)? = null

    @Volatile
    var running: Boolean = false
        private set
    @Volatile internal var videoEncoding: VideoEncodingSelection? = null
        private set

    val currentDisplayId: Int get() = displayId
    internal val isYadeaSource: Boolean get() = independentFrameSink != null

    private val lifecycle = SessionResourceLifecycle()
    private enum class RecoveryResult { SKIPPED, FAILED, REBUILT }
    private data class ActivitySample(
        val displayId: Int, val sampledForMs: Long, val uptime: Long, val state: String,
        val map: MapPreview.ProjectionDisplay?, val mapState: String?, val details: Boolean,
        val output: MapPreview.ProjectionOutput?, val screenCycle: Long,
    )
    private data class MapWindow(val output: MapPreview.ProjectionOutput, val screenCycle: Long, val sample: MapLockRecovery.Sample)
    private data class HomeWindow(
        val displayId: Int,
        val screenCycle: Long,
        val keyguard: Boolean,
        val nativeNavBarVisible: Boolean = false,
    )
    internal class EncoderFallbackExhausted(cause: Exception?) : IllegalStateException("所有主屏编码档都无法启动", cause)

    /** 触摸属于用户主动交互：空闲降帧会话立即临时升帧。 */
    internal fun noteUserInteraction() {
        streamFpsPolicy?.noteInput(SystemClock.uptimeMillis())
        monitorWake?.invoke()
    }

    /** DeX 虚拟屏帧到达（壁纸合成器 onFrameAvailable）说明画面正在变化。 */
    internal fun noteContentChanged() {
        streamFpsPolicy?.noteContentChanged(SystemClock.uptimeMillis())
    }

    suspend fun start(context: Context, attempt: Long = 0, current: () -> Boolean = { true }): String {
        appCtx = context.applicationContext
        val ticket = lifecycle.ticket()
        return lifecycle.start(ticket, current, { stopLocked() }) {
            startLocked(context.applicationContext, ticket, attempt) { lifecycle.isCurrent(ticket) && current() }
        } ?: "会话已停止，取消界面启动"
    }

    suspend fun startForYadea(
        context: Context,
        onVideo: (ByteArray, Long, Int) -> Unit,
        onAudio: (ShortArray, Int, Int) -> Unit,
        onPageChanged: () -> Unit,
    ): String {
        independentPageChanged = onPageChanged
        independentFrameSink = onVideo
        independentAudioSink = onAudio
        val result = start(context) { io.github.q1029436821.dexcar.session.DexCarRepo.yadeaSourceOwned }
        if (!running) {
            independentFrameSink = null
            independentAudioSink = null
            independentPageChanged = null
        }
        return result
    }

    suspend fun stopForYadea() {
        val retired = lifecycle.retire()
        lifecycle.stop(retired) {
            stopLocked()
            MapPreview.release()
        }
        independentFrameSink = null
        independentAudioSink = null
        independentPageChanged = null
        main.post { yadeaTouchGesture.cancelIfRetired() }
    }

    internal fun yadeaVideoPageChanged() {
        independentPageChanged?.invoke()
    }

    internal fun offerYadeaVideo(data: ByteArray, ptsUs: Long, codec: io.github.q1029436821.dexcar.settings.VideoCodec) {
        independentFrameSink?.invoke(data, ptsUs, codec.wireId)
    }

    internal fun yadeaCanvasSize(): Pair<Int, Int> = width to height

    /** Observe and recover the source owned by this engine. The native screen gate still controls video. */
    suspend fun monitor(context: Context, attempt: Long, engine: Long, current: () -> Boolean,
                        onVideoStatus: (VideoEncodingSelection?, Boolean) -> Unit) = coroutineScope {
        val app = context.applicationContext
        val ticket = lifecycle.ticket()
        fun active() = lifecycle.isCurrent(ticket) && current()
        suspend fun stopForRecovery(keepAudio: Boolean = false, preserveDesktop: Boolean = false) {
            if (active()) onVideoStatus(null, false)
            stopLocked(keepAudio, preserveAudioRecovery = true, preserveDesktop = preserveDesktop)
        }
        val power = app.getSystemService(PowerManager::class.java)
        val keyguard = app.getSystemService(KeyguardManager::class.java)
        val displays = app.getSystemService(DisplayManager::class.java)
        physicalPanelPolicy.reset()
        val events = Channel<Pair<String, Long>>(Channel.BUFFERED)
        fun recordScreenChange(): Long {
            val cycle = MapController.advanceScreenCycle()
            cancelRetiredHomeTouches()
            MapController.cancelRetiredFullscreenTouch()
            return cycle
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                if (!active()) return
                recordScreenChange()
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
        val lockKeepAlive = ProjectionLockKeepAlive()
        var wakeGraceUntil = 0L
        var lastWakeLogAt = 0L
        var nextBrightnessRestoreAt = 0L
        var unlockedSinceUptime = 0L
        var hiddenReapplyUntil = 0L
        var nextHiddenReapplyAt = 0L
        var lockTaskbarVisible = false
        pendingLockLaunch = null
        var fpsCapWarnedTarget = -1
        var resourceHiddenApplied = false
        var screenGrantSeen = false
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
        val wakeMonitor: () -> Unit = { events.trySend("interaction" to SystemClock.elapsedRealtime()); Unit }
        monitorWake = wakeMonitor
        val activitySamples = Channel<ActivitySample>(Channel.CONFLATED)
        val mapWindow = AtomicReference<MapWindow?>()
        val homeWindow = AtomicReference<HomeWindow?>()
        // The shell dump can outlive cancellation briefly. Keep its wait out of
        // the session monitor's child jobs so it cannot delay reconnect cleanup.
        val activityDiagnostics = scope.launch {
            val navBarStability = DexLockTaskbarPolicy.NativeNavBarStability()
            var navBarKey: Pair<Int, Long>? = null
            for (sample in activitySamples) {
                fun currentDisplay() = isActive && active() && displayId == sample.displayId
                if (!currentDisplay()) continue
                fun logVisibility(event: String, describe: (Int) -> String) {
                    log("event=$event displayId=${sample.displayId} sampledForMs=${sample.sampledForMs} ${sample.state} ${describe(sample.displayId)}")
                    val map = sample.map?.takeIf { it === MapPreview.diagnosticDisplay() } ?: return
                    log("event=$event displayRole=map displayId=${map.id} sampledForMs=${sample.sampledForMs} ${sample.mapState} ${describe(map.id)}")
                }
                if (sample.details && SettingsStore.debugLogEnabled) {
                    val configuration = SpikeShell.status()
                    if (!currentDisplay()) continue
                    log("event=display_configuration sampledForMs=${sample.sampledForMs} $configuration")
                }
                val windows = ShizukuTools.exec("timeout 2 dumpsys window windows", timeoutMs = 2_500,
                    canStart = ::currentDisplay)
                if (!currentDisplay()) continue
                val map = sample.map?.takeIf { it === MapPreview.diagnosticDisplay() }
                if (windows.ok && sample.screenCycle == MapController.screenCycle) {
                    val visibleOnHome = ProjectedActivityDiagnostics.visibleWindows(windows.out, sample.displayId)
                    val home = visibleOnHome.firstOrNull()
                    val key = sample.displayId to sample.screenCycle
                    if (navBarKey != key) {
                        navBarKey = key
                        navBarStability.reset()
                    }
                    // 原生底栏必须连续三次采样都确认可见才切换；单帧闪现不收起补位栏。
                    val nativeNavBarVisible = navBarStability.observe(visibleOnHome.any { it.isNativeNavigationBarPanel })
                    homeWindow.set(
                        HomeWindow(
                            displayId = sample.displayId,
                            screenCycle = sample.screenCycle,
                            keyguard = home?.isKeyguard == true,
                            nativeNavBarVisible = nativeNavBarVisible,
                        ),
                    )
                    val output = sample.output
                    if (map != null && output != null && output === MapPreview.currentProjectionOutput()) {
                        val window = ProjectedActivityDiagnostics.visibleWindow(windows.out, map.id)
                        val kind = when {
                            window?.isKeyguard == true -> MapLockRecovery.Window.KEYGUARD
                            window != null && window.owner == MapPreview.diagnosticMapPackage() -> MapLockRecovery.Window.MAP
                            else -> MapLockRecovery.Window.OTHER
                        }
                        mapWindow.set(MapWindow(output, sample.screenCycle, MapLockRecovery.Sample(sample.uptime, kind)))
                    }
                }
                if (!sample.details) continue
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
        var observedOutput: MapPreview.ProjectionOutput? = null
        var observedMap: MapPreview.ProjectionDisplay? = null
        var observedScreenCycle = 0L
        val lockRecovery = MapLockRecovery(MapController.mapPausedForLock)
        val homePower = ProjectionPowerRecovery()
        val mapPower = ProjectionPowerRecovery()
        val unlockRecovery = MapUnlockRecovery()
        var retryRequest = MapController.mapUnlockRetryRequest
        fun phoneUnlocked() = keyguard?.isKeyguardLocked == false && !keyguard.isDeviceLocked
        var nextMapWindowProbe = 0L
        var nextNativeNavBarConfirm = 0L
        var nativeNavBarConfirmsLeft = 0
        var lockProbeUntil = 0L
        var previousKeyguard = false
        var trueScreenOffApplied: Boolean? = null
        var physicalPanelPrevUnlocked: Boolean? = null
        var physicalPanelPrevInteractive: Boolean? = null
        val minStreamBitrate = if (plan.width.toLong() * plan.height <= 1280L * 720L) {
            DexStreamPolicy.BITRATE_720P_MIN
        } else 5_000_000
        val abrPolicy = VideoBitrateAdaptationPolicy(
            // 720P 固定 3~6.5Mbps：低于 3Mbps 文字/导航细节明显发糊，高于 6.5Mbps 容易挤占 Wi-Fi 上行。
            // 冷启动前几秒 DeX 桌面仍在加载，帧数少且 ACK 统计滞后，连续 3 个低窗口才降档，
            // 链路恢复健康后再逐步回升到 6.5Mbps 上限，避免一次瞬时抖动把整段会话锁死在低码率。
            consecutiveLow = 3,
            warmupMs = 8_000L,
            recoveryStableMs = 7_500L,
            recoveryStepFactor = 1.35,
            recoveryHeadroom = 0.70,
            minBitrate = minStreamBitrate,
        )
        var abrCaster: SpikeCaster? = null
        // 编码器在换场景/恢复主屏的 I 帧瞬间会超出目标码率；测到超限后先降档并静默 ABR 一段时间。
        var bitrateGuardUntil = 0L
        // 切屏恢复保护只是 6 秒临时限速，到时要恢复到原目标码率；否则一次借屏就会把 6.5M 永久压到 4.5M。
        var resumeRestoreBitrate = 0
        var peakGuard: DexStreamPolicy.PeakBitrateGuard? = null
        var lastPeakMeasureAt = 0L
        var keyguardHintCycle = -1L
        var previousUnlocked: Boolean? = null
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
        fun mapFrameTime(mode: MapPresentation) = if (mode == MapPresentation.FULLSCREEN)
            MapController.lastFullscreenFrameAtMs else MapPreview.lastCardFrameAtMs()
        fun logMapFrame(map: MapPreview.ProjectionDisplay, reason: String, lockState: String) {
            if (map !== MapPreview.diagnosticDisplay()) return
            val mode = mapMode(map)
            val lastFrame = mapFrameTime(mode)
            val age = lastFrame?.let { (SystemClock.uptimeMillis() - it).coerceAtLeast(0) }
            log("event=map_frame displayId=${map.id} reason=$reason mode=$mode " +
                "$lockState surfaceFrameAgeMs=${age ?: "unknown"}")
        }
        try {
            val monitorStartedAt = SystemClock.elapsedRealtime()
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
                val mainAlive = ShizukuTools.isReady
                val userService = SpikeShell.userServiceBinder
                val id = displayId
                val display = displays?.getDisplay(id)
                val homeState = displayState(id, display)
                val homeDisplayState = if (id > 0) display?.state else null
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
                val keyguardShowing = keyguard?.isKeyguardLocked == true
                val interactive = power?.isInteractive
                val lockState = "interactive=$interactive locked=${keyguard?.isDeviceLocked} keyguard=$keyguardShowing"
                val state = "$lockState shizukuMain=$mainAlive shizukuUser=${userService != null} " +
                    "displayId=$id $homeState screenOwner=$screenOwner video=${pipeline.videoStream}"
                if (event != null || state != previous) {
                    log("event=${event?.first ?: "state_changed"} eventElapsedMs=${event?.second ?: SystemClock.elapsedRealtime()} $state")
                    previous = state
                }
                // 连接/正常使用时不再长期压最低亮度：只有锁屏保活把框架拉回 interactive 前才临时隐藏屏幕；
                // 一旦真正解锁并开始使用手机，立即恢复用户原来的亮度/自动亮度/息屏时间。
                // WAKEUP 后 keyguard 状态可能短暂滞后，只有 USER_PRESENT 或稳定解锁超过 800ms
                // 才允许恢复亮度，避免刚锁屏/刚唤醒就把锁屏点亮。
                val restoreNow = SystemClock.uptimeMillis()
                val rawUnlocked = interactive == true && !keyguardShowing && keyguard?.isDeviceLocked != true
                if (rawUnlocked) {
                    if (unlockedSinceUptime == 0L) unlockedSinceUptime = restoreNow
                } else {
                    unlockedSinceUptime = 0L
                }
                val userPresentEvent = event?.first == Intent.ACTION_USER_PRESENT
                val settledUnlocked = rawUnlocked && (userPresentEvent ||
                    (restoreNow >= wakeGraceUntil && unlockedSinceUptime != 0L &&
                        restoreNow - unlockedSinceUptime >= 800L))
                // 物理主屏断电：只切面板供电，系统框架保持 interactive，独立显示组的虚拟屏继续全速渲染。
                // 投屏就绪后默认断电；用户按电源键/解锁时临时点亮，手机熄屏/锁屏后重新断电。
                val panelProjectionActive = running && id > 0
                var panelWakeForUser = false
                var panelSleepQueried = false
                var panelPowerKeySleep = false
                if (panelProjectionActive && physicalPanelPolicy.state == PhysicalPanelPolicy.State.IDLE) {
                    if (physicalPanelPolicy.requestProjectionOff(now) == PhysicalPanelPolicy.Action.POWER_OFF) {
                        logLockActivitySnapshot("before_panel_off", id)
                        val ok = SpikeShell.setPhysicalScreenPower(false)
                        physicalPanelPolicy.onPowerOffResult(ok)
                        log("event=physical_panel off ok=$ok state=${physicalPanelPolicy.state} " +
                            "interactive=$interactive keyguard=$keyguardShowing displayId=$id")
                        logLockActivitySnapshot("after_panel_off", id)
                    }
                }
                val panelInteractiveDropped = physicalPanelPrevInteractive == true && interactive == false
                // ISS-06: 必须使用稳定解锁态 settledUnlocked，避免 lock_keepalive wake 瞬态 keyguard=false 误判解锁。
                val panelUnlockedByUser = settledUnlocked && physicalPanelPrevUnlocked == false
                if (rawUnlocked != settledUnlocked) {
                    log("event=unlock_settle rawUnlocked=$rawUnlocked settledUnlocked=$settledUnlocked " +
                        "prevUnlocked=$physicalPanelPrevUnlocked keyguard=$keyguardShowing " +
                        "interactive=$interactive state=${physicalPanelPolicy.state}")
                }
                when (physicalPanelPolicy.state) {
                    PhysicalPanelPolicy.State.PROJECTION_OFF -> {
                        if (userPresentEvent || panelUnlockedByUser) {
                            logLockActivitySnapshot("before_user_unlock", id)
                            val ok = physicalPanelPolicy.onUserAwake() == PhysicalPanelPolicy.Action.POWER_ON &&
                                SpikeShell.setPhysicalScreenPower(true)
                            physicalPanelPolicy.onPowerOnResult(ok, userVisible = true)
                            if (ok) runCatching { DexScreen.releaseLockWake("user_unlock") }
                            log("event=physical_panel on reason=user_unlock ok=$ok " +
                                "rawUnlocked=$rawUnlocked settledUnlocked=$settledUnlocked " +
                                "panelUnlockedByUser=$panelUnlockedByUser state=${physicalPanelPolicy.state}")
                            logLockActivitySnapshot("after_user_unlock", id)
                        } else if (panelInteractiveDropped && interactive == false && keyguardShowing &&
                            restoreNow >= wakeGraceUntil) {
                            panelSleepQueried = true
                            val sleepDump = runCatching {
                                ShizukuTools.exec(
                                    "timeout 1 dumpsys power | grep -iE 'SleepReason|sleep_reason'",
                                    1_800,
                                )
                            }.getOrNull()
                            panelPowerKeySleep = sleepDump?.ok == true &&
                                DexScreenPolicy.explicitPowerKeySleep(sleepDump.out)
                            if (panelPowerKeySleep) {
                                val ok = physicalPanelPolicy.onUserAwake() == PhysicalPanelPolicy.Action.POWER_ON &&
                                    SpikeShell.setPhysicalScreenPower(true)
                                physicalPanelPolicy.onPowerOnResult(ok, userVisible = true)
                                if (ok) runCatching { DexScreen.releaseLockWake("user_power") }
                                panelWakeForUser = ok
                                log("event=physical_panel on reason=user_power ok=$ok state=${physicalPanelPolicy.state}")
                            } else {
                                log("event=physical_panel keep_off reason=screen_sleep " +
                                    "interactive=$interactive keyguard=$keyguardShowing")
                            }
                        }
                    }
                    PhysicalPanelPolicy.State.USER_VISIBLE -> {
                        if (panelInteractiveDropped && interactive == false) {
                            val ok = physicalPanelPolicy.onUserScreenOff() == PhysicalPanelPolicy.Action.POWER_OFF &&
                                SpikeShell.setPhysicalScreenPower(false)
                            physicalPanelPolicy.onPowerOffResult(ok)
                            log("event=physical_panel off reason=user_screen_off ok=$ok " +
                                "state=${physicalPanelPolicy.state}")
                        }
                    }
                    PhysicalPanelPolicy.State.IDLE -> Unit
                }
                physicalPanelPrevUnlocked = settledUnlocked
                physicalPanelPrevInteractive = interactive
                // 锁屏时三星会隐藏原生 DeX 底部任务栏：用 DexCar 自己的底部任务栏补齐
                // 三键导航与运行应用图标。顶部只读状态栏已按用户要求移除，不再显示；
                // 任务栏可见性与解锁状态独立计算：熄屏/锁屏/设备锁定立即显示，解锁稳定后才收起。
                val observedHome = homeWindow.get()
                val nativeNavBarVisible = observedHome != null &&
                    observedHome.displayId == id &&
                    observedHome.screenCycle == MapController.screenCycle &&
                    observedHome.nativeNavBarVisible
                val desktopVisible = dexActive &&
                    !CarRecentsPanel.isOpen(id) &&
                    !CarRecentsOverlay.isOpenFor(id) &&
                    DexDisplayState.desktopVisible
                val lockTaskbarWant = DexLockTaskbarPolicy.nextVisible(
                    currentlyVisible = lockTaskbarVisible,
                    projectionActive = running && id > 0,
                    displayId = id,
                    keyguardShowing = keyguardShowing,
                    deviceLocked = keyguard?.isDeviceLocked == true,
                    interactive = interactive,
                    settledUnlocked = settledUnlocked,
                    desktopVisible = desktopVisible,
                    nativeNavBarVisible = nativeNavBarVisible,
                )
                if (lockTaskbarWant != lockTaskbarVisible) {
                    lockTaskbarVisible = lockTaskbarWant
                    log("event=lock_taskbar visible=$lockTaskbarWant displayId=$id " +
                        "interactive=$interactive keyguard=$keyguardShowing " +
                        "locked=${keyguard?.isDeviceLocked} settledUnlocked=$settledUnlocked " +
                        "desktopVisible=$desktopVisible nativeNavBarVisible=$nativeNavBarVisible")
                    if (!lockTaskbarWant) DexLockAppDrawer.closeForDisplay(id, "lock_bar_hidden")
                    DexLockTaskbar.requestRefresh()
                }
                DexLockTaskbar.sync(
                    app, id, lockTaskbarVisible,
                    dexTaskbarHeight.takeIf { it > 0 } ?: 56,
                )
                val deferredLockTask = pendingLockLaunch
                if (deferredLockTask != null && settledUnlocked && !lockTaskbarVisible) {
                    // 锁屏期间点击补位任务栏图标不能立刻 bringTaskToFront（Android 17 WMS 会把任务
                    // 移成 400,40-1040,664 的损坏 fullscreen）；先挂起，待解锁稳定后按正常桌面路径恢复。
                    pendingLockLaunch = null
                    scope.launch {
                        val startedAt = SystemClock.uptimeMillis()
                        val result = try {
                            DexWindowControl.bringTaskToFront(deferredLockTask, id)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (t: Throwable) {
                            "ERR:${t.javaClass.simpleName}:${t.message.orEmpty().take(80)}"
                        }
                        log("event=pending_lock_launch displayId=$id pkg=${deferredLockTask.packageName} " +
                            "costMs=${SystemClock.uptimeMillis() - startedAt} result=${result.take(160)}")
                        DexLockTaskbar.requestRefresh()
                    }
                }
                // 锁屏真息屏：不唤醒物理屏、不持 FULL_WAKE_LOCK；先释放可能残留的保活锁并还原亮度设置。
                // 若因此导致 VirtualDisplay 被系统限流，用户可在设置页关闭“锁屏真息屏”。
                // 物理屏断电可用时不再走会让系统 Doze 限流的“锁屏真息屏”；
                // 仅当物理屏断电连续失败回退时才沿用旧实验开关。
                val trueScreenOff = SettingsStore.lockScreenOff && physicalPanelPolicy.fallbackToSystemSleep()
                val modeChanged = trueScreenOff != trueScreenOffApplied
                val justEnabledTrueScreenOff = modeChanged && trueScreenOff
                if (modeChanged) {
                    trueScreenOffApplied = trueScreenOff
                    log("event=lock_keepalive screen_off_mode=$trueScreenOff fullWake=${DexScreen.isLockWakeHeld} " +
                        "hidden=${DexScreen.isHidden} keyguard=$keyguardShowing interactive=$interactive")
                }
                if (trueScreenOff) {
                    if (DexScreen.isHidden || DexScreen.isLockWakeHeld) {
                        val released = DexScreen.showForUnlocked()
                        hiddenReapplyUntil = 0L
                        nextHiddenReapplyAt = 0L
                        log("event=lock_keepalive release_for_true_screen_off restored=$released " +
                            "fullWake=${DexScreen.isLockWakeHeld} hidden=${DexScreen.isHidden}")
                    }
                    // 从锁屏保活态切到真息屏时屏幕可能仍亮着；仅在切换瞬间按一次电源键让它立刻熄灭，
                    // 不做循环唤醒/熄屏，用户主动点亮锁屏输入密码时不会被再次熄灭。
                    if (justEnabledTrueScreenOff && keyguardShowing && interactive == true && restoreNow >= wakeGraceUntil) {
                        val sleep = runCatching { ShizukuTools.exec("input keyevent 26", 2_000) }.getOrNull()
                        wakeGraceUntil = SystemClock.uptimeMillis() + WAKE_POWER_GRACE_MS
                        log("event=lock_keepalive true_screen_off exit=${sleep?.code} err=${sleep?.err?.take(80)}")
                    }
                }
                if (DexScreenPolicy.shouldRestoreForUse(
                        interactive, keyguardShowing, keyguard?.isDeviceLocked, DexScreen.isHidden,
                        settled = settledUnlocked,
                    ) && !trueScreenOff && restoreNow >= nextBrightnessRestoreAt) {
                    val restored = DexScreen.showForUnlocked()
                    nextBrightnessRestoreAt = SystemClock.uptimeMillis() + if (restored) 0L else 1_500L
                    if (restored) {
                        unlockedSinceUptime = 0L
                        hiddenReapplyUntil = 0L
                        nextHiddenReapplyAt = 0L
                        log("event=lock_brightness_restore mode=unlocked")
                    }
                }
                // 物理电源键熄屏会把 VirtualDisplay 推入 DOZE/DOZE_SUSPEND，合成随后停摆。
                // 锁屏/息屏期间也持续把系统框架保持 interactive（安全锁屏仍是锁定的，不绕过密码），
                // 让 ALWAYS_UNLOCKED 虚拟屏继续全速渲染；不能因为 keyguard locked 就停止唤醒。
                // 仅锁屏隐藏期间把亮度压到 0，先隐藏再 WAKEUP，避免锁屏以正常亮度闪亮。
                val screenOffEvent = event?.first == Intent.ACTION_SCREEN_OFF
                val homeDisplayAwakeForWake = id <= 0 || homeDisplayState == Display.STATE_ON
                val wakeGraceNow = SystemClock.uptimeMillis() < wakeGraceUntil
                if (panelWakeForUser) {
                    val shown = DexScreen.showForUnlocked()
                    wakeGraceUntil = SystemClock.uptimeMillis() + WAKE_POWER_GRACE_MS
                    val wake = runCatching { ShizukuTools.exec("input keyevent 224", 3_000) }.getOrNull()
                    lockKeepAlive.noteWake(now, MapController.screenCycle, screenOffEvent)
                    hiddenReapplyUntil = 0L
                    nextHiddenReapplyAt = 0L
                    log("event=physical_panel wake_for_user shown=$shown interactive=$interactive " +
                        "keyguard=$keyguardShowing wakeExit=${wake?.code} err=${wake?.err?.take(80)}")
                } else if (!trueScreenOff && ShizukuTools.isReady &&
                    lockKeepAlive.shouldWake(now, MapController.screenCycle, screenOffEvent, running, mainAlive,
                        interactive, homeDisplayAwakeForWake)) {
                    val cycle = MapController.screenCycle
                    // 只有系统休眠原因明确是“电源键”才允许重新显示锁屏；自动息屏/超时/Doze
                    // 仍保持黑屏隐藏并静默 WAKEUP，不能因为车机触摸重置了息屏计时器就把手机点亮。
                    val powerKeySleep = panelPowerKeySleep || if (!panelSleepQueried && DexScreen.isHidden &&
                        keyguardShowing && !wakeGraceNow && interactive == false) {
                        val sleepDump = runCatching {
                            ShizukuTools.exec(
                                "timeout 1 dumpsys power | grep -iE 'SleepReason|sleep_reason'",
                                1_800,
                            )
                        }.getOrNull()
                        sleepDump?.ok == true && DexScreenPolicy.explicitPowerKeySleep(sleepDump.out)
                    } else false
                    val prepare = DexScreenPolicy.beforeWake(
                        screenOffEvent, DexScreen.isHidden, keyguardShowing, interactive, wakeGraceNow,
                        powerKeySleep,
                    )
                    // ISS-07/08: PhysicalPanelPolicy 已通过 SurfaceControl 断电时跳过冗余 hideForLock 写入，
                    // 保留 DexScreen 作为物理屏断电未生效/失败时的兜底。
                    val panelOffActive = physicalPanelPolicy.state == PhysicalPanelPolicy.State.PROJECTION_OFF
                    val ready = when (prepare) {
                        DexScreenPolicy.BeforeWake.HIDE_FOR_LOCK ->
                            if (panelOffActive && !DexScreen.isHidden) {
                                // 物理面板已断电时不再写亮度设置，但必须持有 FULL_WAKE_LOCK：
                                // 否则 WAKEUP 后约 5~6 秒系统会再次自动 Doze，形成
                                // SCREEN_OFF→WAKEUP→SCREEN_OFF 死循环（每 6 秒一轮，既发热又卡）。
                                runCatching { DexScreen.ensureLockWake("panel_off_keepalive") }.getOrDefault(false)
                            } else DexScreen.hideForLock()
                        DexScreenPolicy.BeforeWake.SHOW_FOR_UNLOCK -> DexScreen.showForUnlocked()
                    }
                    if (!ready) {
                        lockKeepAlive.noteWake(now, cycle, screenOffEvent)
                        if (now - lastWakeLogAt >= 5_000L) {
                            lastWakeLogAt = now
                            log("event=lock_keepalive skip_wake reason=prepare_failed prepare=$prepare " +
                                "interactive=$interactive displayAwake=$homeDisplayAwakeForWake " +
                                "keyguard=$keyguardShowing hidden=${DexScreen.isHidden}")
                        }
                    } else {
                        wakeGraceUntil = SystemClock.uptimeMillis() + WAKE_POWER_GRACE_MS
                        val wake = runCatching { ShizukuTools.exec("input keyevent 224", 3_000) }.getOrNull()
                        lockKeepAlive.noteWake(now, cycle, screenOffEvent)
                        if (DexScreen.isHidden) {
                            // One UI 会在 WAKEUP 时把亮度恢复成点亮前的值，唤醒后立即并短时间重复压回 0。
                            DexScreen.reapplyHidden()
                            hiddenReapplyUntil = SystemClock.uptimeMillis() + 2_000L
                            nextHiddenReapplyAt = SystemClock.uptimeMillis() + 250L
                        } else {
                            hiddenReapplyUntil = 0L
                            nextHiddenReapplyAt = 0L
                        }
                        if (wake?.code == 0 || now - lastWakeLogAt >= 5_000L) {
                            lastWakeLogAt = now
                            val reason = when {
                                prepare == DexScreenPolicy.BeforeWake.SHOW_FOR_UNLOCK -> "power_key"
                                screenOffEvent -> "screen_off"
                                else -> "inactive"
                            }
                            log("event=lock_keepalive wake cycle=$cycle reason=$reason interactive=$interactive " +
                                "displayAwake=$homeDisplayAwakeForWake keyguard=$keyguardShowing " +
                                "secure=${keyguard?.isKeyguardSecure} hidden=${DexScreen.isHidden} " +
                                "fullWake=${DexScreen.isLockWakeHeld} " +
                                "exit=${wake?.code} err=${wake?.err?.take(80)}")
                        }
                    }
                }
                // WAKEUP 后把隐藏设置重新压一遍，覆盖系统唤醒时恢复的旧亮度；只持续 2 秒，避免持续拉起 shell。
                val reapplyNow = SystemClock.uptimeMillis()
                if (!trueScreenOff && DexScreen.isHidden && reapplyNow >= nextHiddenReapplyAt && reapplyNow <= hiddenReapplyUntil) {
                    val ok = DexScreen.reapplyHidden()
                    nextHiddenReapplyAt = reapplyNow + 450L
                    if (!ok) {
                        log("event=lock_brightness_reapply ok=false hidden=${DexScreen.isHidden}")
                    }
                }
                // 锁屏态下 DeX 虚拟屏的 ALWAYS_UNLOCKED 标志保证它不被 Keyguard 覆盖。
                // 绝不自动调用 wm dismiss-keyguard：即使手机只设了滑动锁屏，自动收起也会把手机
                // 解锁、恢复亮度并收起车机补位任务栏；车机操作和息屏超时都不应改变用户锁屏状态。
                if (keyguardShowing && interactive == true && running && id > 0 && recovery == null) {
                    val cycle = MapController.screenCycle
                    if (keyguardHintCycle != cycle) {
                        keyguardHintCycle = cycle
                        log("CARUI-FPS: keyguard active; keep virtual display alive without dismissing keyguard " +
                            "cycle=$cycle secure=${keyguard?.isKeyguardSecure}")
                    }
                }
                val activityState = "$lockState $homeState"
                val map = MapPreview.diagnosticDisplay()
                val output = MapPreview.currentProjectionOutput()
                output?.cardFirstFrame?.let { probe ->
                    if (active() && output === MapPreview.currentProjectionOutput()) probe.timeout(SystemClock.uptimeMillis())
                }
                val mode = map?.let(::mapMode)
                val mapState = map?.let { "$lockState mode=$mode ${displayState(it.id, displays?.getDisplay(it.id))}" }
                val activityKey = "$id $mainAlive $activityState map=${map?.id} $mapState"
                val uptime = SystemClock.uptimeMillis()
                if (!active()) break
                val unlocked = phoneUnlocked()
                var observedCycle = MapController.screenCycle
                if (previousUnlocked?.let { it != unlocked } == true && observedCycle == observedScreenCycle) {
                    observedCycle = recordScreenChange()
                }
                previousUnlocked = unlocked
                val screenCycleChanged = observedCycle != observedScreenCycle
                val outputChanged = output !== observedOutput || screenCycleChanged
                if (outputChanged || map !== observedMap) {
                    lockRecovery.invalidateEvidence(sameDisplayAndCycle = !screenCycleChanged && map === observedMap)
                    observedMap = map
                    observedOutput = output
                    observedScreenCycle = observedCycle
                    nextMapWindowProbe = 0L
                    if (keyguardShowing) lockProbeUntil = uptime + 3_000
                }
                if (keyguardShowing != previousKeyguard) {
                    if (keyguardShowing) lockProbeUntil = uptime + 3_000
                    nextMapWindowProbe = 0L
                    previousKeyguard = keyguardShowing
                    // 锁屏/解锁后任务栈里的 visible 标记会短暂保留旧值，立刻让 DeX 轮询按窗口
                    // Z 序重算桌面状态；桌面原本就在最前时顺手刷新一次 launcher，避免小组件宿主被回收。
                    DexDisplayState.requestTaskRefresh()
                    if (keyguardShowing && dexActive && privateHome == null && id > 0 &&
                        DexDisplayState.desktopVisible) {
                        scope.launch { DexDisplay.refreshDesktopAfterLock(id) }
                    }
                }
                MapController.updateMapPhoneLock(!unlocked, screenCycleChanged)
                val homeDisplayStateNow = displays?.getDisplay(id)?.state
                val projectionNeedsPower = keyguardShowing || interactive == false ||
                    homeDisplayStateNow == Display.STATE_DOZE || homeDisplayStateNow == Display.STATE_DOZE_SUSPEND ||
                    homeDisplayStateNow == Display.STATE_OFF
                // Try the actual attached outputs before latching the lock fallback. Never power
                // a parked display, private Presentation, or a different UserService's display.
                if (projectionNeedsPower && running && mainAlive && userService != null &&
                    displayService === userService && displays != null && recovery == null &&
                    uptime >= wakeGraceUntil) {
                    fun stillCurrent() = active() && running && displayId == id && displayService === userService &&
                        MapController.screenCycle == observedCycle && ShizukuTools.isReady &&
                        SpikeShell.userServiceBinder === userService &&
                        (keyguard?.isKeyguardLocked == true || power?.isInteractive == false ||
                            displays?.getDisplay(id)?.state?.let { it != Display.STATE_ON } == true)
                    fun requestPower(target: Int) = SpikeShell.restoreProjectionDisplayPower(userService, target)
                    val homeResult = if (privateHome == null) homePower.restoreIfOff(id, observedCycle,
                        { display?.state }, { privateHome == null && stillCurrent() }, ::requestPower) else null
                    val mapResult = if (map != null && output?.display === map) mapPower.restoreIfOff(map.id, observedCycle,
                        { displays.getDisplay(map.id)?.state },
                        { MapPreview.currentProjectionOutput() === output && stillCurrent() }, ::requestPower) else null
                    if (homeResult != null) log("event=projection_power role=home $homeResult")
                    if (mapResult != null) log("event=projection_power role=map $mapResult")
                    // Re-sample state and window evidence after a power transition.
                    if (homeResult != null || mapResult != null || MapController.screenCycle != observedCycle) continue
                }
                val mapRecoveryTarget = MapController.recoveryTarget()
                var readyToRestore = false
                if (map != null && output != null && output.display === map) {
                    val displayOn = displays?.getDisplay(map.id)?.let { it.state == Display.STATE_ON }
                    fun currentWindow() = mapWindow.get()?.takeIf { it.output === output && it.screenCycle == observedCycle }?.sample
                    fun currentFrame() = mapFrameTime(output.mode)?.takeIf { it >= output.attachedAt }
                    val window = currentWindow()
                    val frameAt = currentFrame()
                    // 熄屏唤醒后的 3 秒内，显示电源状态可能还是 DOZE/OFF；这段时间不锁存“锁屏暂停”，
                    // 避免一次正常的熄屏保活把正在导航的全屏地图降级成卡片。
                    val blocked = if (uptime < wakeGraceUntil) MapController.mapPausedForLock
                    else lockRecovery.observe(uptime, keyguardShowing, displayOn, frameAt, window,
                        checkFrameStall = !output.alwaysUnlocked)
                    readyToRestore = !blocked && MapController.mapPausedForLock
                    if (blocked != MapController.mapPausedForLock) {
                        log("event=map_lock_transition displayId=${map.id} paused=$blocked mode=${output.mode} " +
                            "window=${window?.window} displayOn=$displayOn frameAgeMs=${frameAt?.let { uptime - it }}")
                        MapController.updateLockFallback(blocked,
                            current = { active() && displayId == id && MapPreview.diagnosticDisplay() === map },
                            evidenceCurrent = { output === MapPreview.currentProjectionOutput() &&
                                MapController.screenCycle == observedCycle && SystemClock.uptimeMillis() - uptime <= 1_000 &&
                                (blocked || !keyguardShowing ||
                                    lockRecovery.powerRestored(SystemClock.uptimeMillis(), currentFrame(), currentWindow())) },
                            locked = { keyguard?.isKeyguardLocked == true },
                            canRestore = {
                                MapController.screenCycle == observedCycle && if (!keyguardShowing) phoneUnlocked()
                                else keyguard?.isKeyguardLocked == true && ShizukuTools.isReady &&
                                    MapPreview.diagnosticDisplay() === map && displays?.getDisplay(map.id)?.state == Display.STATE_ON &&
                                    lockRecovery.waitingForPower && currentWindow()?.window == MapLockRecovery.Window.MAP
                            },
                            expectedRecovery = mapRecoveryTarget)
                    }
                    if (!blocked && !MapController.mapPausedForLock) {
                        lockRecovery.restored()
                    }
                }
                val requestedRetry = MapController.mapUnlockRetryRequest
                if (requestedRetry != retryRequest) {
                    retryRequest = requestedRetry
                    unlockRecovery.retryNow(uptime)
                }
                val action = unlockRecovery.next(uptime, unlocked, MapController.mapPausedForLock,
                    visible = mapRecoveryTarget != null, ready = readyToRestore, screenCycle = observedCycle, target = mapRecoveryTarget)
                if (action != null && MapController.recoverMapAfterUnlock(action) {
                        active() && id > 0 && displayId == id && MapController.screenCycle == observedCycle &&
                            phoneUnlocked() && MapController.recoveryTarget() == mapRecoveryTarget
                    }) {
                    unlockRecovery.finished(action, SystemClock.uptimeMillis())
                }
                if (unlocked && mapRecoveryTarget != null &&
                    output?.surfaceRebind?.isDue(uptime, MapPreview.lastCardFrameAtMs()) == true) {
                    MapController.rebindRetainedCard(output, mapRecoveryTarget,
                        sessionCurrent = { active() && displayId == id },
                        unlocked = { MapController.screenCycle == observedCycle && phoneUnlocked() })
                }
                val changed = activityKey != previousActivityState
                val probeMap = output != null && uptime >= nextMapWindowProbe &&
                    (outputChanged || keyguardShowing != MapController.mapPausedForLock ||
                        (lockRecovery.waitingForPower && displays?.getDisplay(output.display.id)?.state == Display.STATE_ON))
                val confirmNativeNavBar = nextNativeNavBarConfirm != 0L && uptime >= nextNativeNavBarConfirm
                if (mainAlive && id > 0 && (changed || probeMap || confirmNativeNavBar)) {
                    previousActivityState = activityKey
                    val quickly = MapController.mapLockState.value != MapController.LockState.RETRY &&
                        (!keyguardShowing || uptime <= lockProbeUntil)
                    nextMapWindowProbe = uptime + if (quickly) 1_500 else 5_000
                    nextNativeNavBarConfirm = when {
                        changed -> {
                            nativeNavBarConfirmsLeft = 2
                            uptime + 650L
                        }
                        confirmNativeNavBar -> {
                            nativeNavBarConfirmsLeft--
                            if (nativeNavBarConfirmsLeft > 0) uptime + 650L else 0L
                        }
                        else -> nextNativeNavBarConfirm
                    }
                    activitySamples.trySend(ActivitySample(id, now, uptime, activityState, map, mapState, changed, output, observedCycle))
                }
                if (SettingsStore.debugLogEnabled && (lockState != lastLockState || mode != lastMapMode)) {
                    followUpFrameAt = 0L
                    if (lastLockState != null && map != null) {
                        logMapFrame(map, if (lockState != lastLockState) "lock_changed" else "map_mode_changed", lockState)
                        followUpFrameAt = now + 2_000
                    }
                    lastLockState = lockState
                    lastMapMode = mode
                } else if (SettingsStore.debugLogEnabled && followUpFrameAt != 0L && now >= followUpFrameAt) {
                    followUpFrameAt = 0L
                    if (map != null) logMapFrame(map, "follow_up", lockState)
                }
                val originalService = displayService
                val sourcePage = MapController.touchPageStamp()
                val privateDisplayLost = privateHome?.active == false
                val homeMissing = displays != null && id > 0 && display == null
                val privateHomeUnavailable = privateHome != null && (privateDisplayLost || homeMissing)
                if (recovery == null && originalService != null &&
                    (originalService !== userService || (homeMissing && privateHome == null) ||
                        (privateHomeUnavailable && !sourcePage.map))) {
                    pending = true
                }
                val online = videoOnline(pipeline, now)
                val homeCovered = homeWindow.get()?.let { it.displayId == id && it.screenCycle == observedCycle && it.keyguard } == true
                val homeDisplayAwake = homeDisplayState == null || homeDisplayState == Display.STATE_ON
                val watchFrames = !MapController.switchingVideoSource &&
                    interactive != false && !keyguardShowing && homeDisplayAwake
                val stalled = watchdog.observe(now, running && recovery == null && online && watchFrames,
                    pipeline.sourceUnits, pipeline.writtenFrames)
                val retryFrame = !running && online && watchFrames && watchdog.shouldRetry(now)
                // MediaCodec 的 onError 回调只标记失效；真正的停止/释放/重建由下面的恢复流程完成，
                // 这样 InputSurface 和虚拟屏绑定也能一起重建，而不是继续等一个永远不会再出帧的编码器。
                val encoderFatal = if (running && recovery == null) caster?.fatalEncoderError else null
                val lowPower = dexActive && running && SettingsStore.lowPowerVideo
                val lowPowerChanged = dexActive && running && lowPower != fpsAppliedLowPower
                if (dexActive && running && id > 0 && recovery == null && !MapController.switchingVideoSource) {
                    val c = caster
                    val policy = streamFpsPolicy
                    if (c != null && policy != null) {
                        if (lowPowerChanged) fpsAppliedLowPower = lowPower
                        // 车机收回主屏资源时 Rust 已不写视频帧；编码器同步降档，避免不可见 DeX 持续满载。
                        val screenOwned = CarReceiverUi.state.value.screenOwned
                        if (screenOwned == true) screenGrantSeen = true
                        val screenReleased = screenOwned == false && screenGrantSeen
                        val screenNeverGranted = screenOwned == false && !screenGrantSeen &&
                            now - monitorStartedAt >= SCREEN_RELEASE_GRACE_MS
                        val screenHidden = screenReleased || screenNeverGranted
                        if (screenHidden != resourceHiddenApplied) {
                            resourceHiddenApplied = screenHidden
                            // 不能只把编码器 target 降到 5fps：30Hz 主动出帧泵仍会灌满画面，日志实测
                            // cap not enforced actual=30fps。这里直接停掉出帧泵/合成器输出并挂起编码器；
                            // 主屏交回后再恢复并请求 IDR，确保收回期间真正做到 0fps。
                            val compositionPaused = screenHidden && dexWallpaper != null
                            if (screenHidden) {
                                DexFramePump.setPaused(true)
                                dexWallpaper?.setOutputPaused(true)
                                if (compositionPaused) {
                                    c.setSuspended(true)
                                    c.setPushing(false)
                                }
                            } else {
                                if (dexWallpaper != null) {
                                    c.setSuspended(false)
                                    c.setPushing(true)
                                }
                                dexWallpaper?.setOutputPaused(false)
                                DexFramePump.setPaused(false)
                                if (dexWallpaper != null) {
                                    // 主屏刚交回时会立刻请求 IDR；先用 4.5Mbps 顶住 6 秒，避免恢复第一秒冲到 9Mbps。
                                    val resumeCap = 4_500_000
                                    if (streamBitrate > resumeCap) {
                                        val previous = streamBitrate
                                        if (c.updateBitrate(resumeCap)) {
                                            streamBitrate = resumeCap
                                            bitrateGuardUntil = now + 6_000L
                                            resumeRestoreBitrate = previous
                                            peakGuard?.resetRecovery()
                                            log("CARUI-BITCAP: resume-guard bitrate=${previous / 1000}->${resumeCap / 1000}kbps holdMs=6000 restoreTo=${previous / 1000}kbps")
                                        }
                                    }
                                    c.requestSyncFrame()
                                }
                            }
                            log("CARUI-RESOURCE: screenOwned=${screenOwned != false} screenHidden=$screenHidden " +
                                "output=${if (compositionPaused) "paused" else if (screenHidden) "encoder" else "active"}")
                        }
                        // 屏幕隐藏时已经停帧/暂停编码器；其余时间保持车机声明的帧率上限，
                        // 不再把编码器降到 5fps（HAL 本来也压不住 30Hz 出帧泵）。
                        val baseCap = minOf(plan.fps,
                            if (fpsAppliedLowPower) LOW_POWER_STREAM_FPS else plan.fps).coerceIn(1, 120)
                        val activeCap = baseCap
                        val previousCap = policy.maxFps
                        if (activeCap != previousCap) {
                            policy.updateMaxFps(SystemClock.uptimeMillis(), activeCap)
                            log("CARUI-FPS: active_cap=$activeCap previous=$previousCap " +
                                "lowPower=${fpsAppliedLowPower} plan=${plan.fps} screenHidden=$screenHidden " +
                                "fpsCap=${SettingsStore.dexFpsCap}")
                        }
                        if (activeCap <= 30 && !fpsIdleDisabled) {
                            fpsIdleDisabled = true
                            DexCarRepo.log("CARUI-FPS: idle dynamic disabled activeCap=$activeCap; keep constant")
                        }
                        val nowUptime = SystemClock.uptimeMillis()
                        val target = if (fpsIdleDisabled || fpsDynamicUnsupported) activeCap else policy.targetFps(nowUptime)
                        if (target != fpsLastTarget) {
                            val previousTarget = fpsLastTarget
                            val ok = if (fpsDynamicUnsupported && target < activeCap) false else c.updateFrameRate(target)
                            fpsLastTarget = target
                            if (!ok) {
                                if (target < activeCap) {
                                    fpsIdleDisabled = true
                                    fpsDynamicUnsupported = true
                                    fpsLastTarget = activeCap
                                    log("CARUI-FPS: dynamic update rejected target=$target previous=$previousTarget; " +
                                        "keep active_cap=$activeCap without rebuild")
                                } else {
                                    log("CARUI-FPS: active cap update rejected target=$target previous=$previousTarget; " +
                                        "keep current stream without rebuild")
                                }
                            } else {
                                fpsLastVerifyTarget = target
                                fpsLastVerifyUpdateAt = SystemClock.elapsedRealtime()
                                log("CARUI-FPS: target=$target previous=$previousTarget activeCap=$activeCap " +
                                    "lowPower=${fpsAppliedLowPower}")
                            }
                        }
                        if (fpsLastVerifyUpdateAt > 0L &&
                            SystemClock.elapsedRealtime() - fpsLastVerifyUpdateAt >= FPS_VERIFY_DELAY_MS) {
                            val actual = c.lastMeasuredOutputFps
                            val requested = fpsLastVerifyTarget
                            fpsLastVerifyUpdateAt = 0L
                            if (fpsCapIneffective(requested, actual)) {
                                if (requested < activeCap) {
                                    fpsIdleDisabled = true
                                    val reverted = if (!fpsDynamicUnsupported) c.updateFrameRate(activeCap) else false
                                    if (!reverted) fpsDynamicUnsupported = true
                                    fpsLastTarget = activeCap
                                    log("CARUI-FPS: idle dynamic ineffective requested=$requested " +
                                        "actual=${"%.1f".format(actual)}; keep active_cap=$activeCap reverted=$reverted")
                                } else {
                                    // 编码器/虚拟屏可能不接受更低 target；接受实际帧率并继续推流。
                                    // 重建虚拟屏会移除 DeX 任务、闪屏并中断音频，代价远大于多出的几帧。
                                    if (fpsCapWarnedTarget != activeCap) {
                                        fpsCapWarnedTarget = activeCap
                                        log("CARUI-FPS: cap not enforced requested=$requested " +
                                            "actual=${"%.1f".format(actual)}; keep stream without rebuild")
                                    }
                                }
                            }
                        }
                    }
                }
                // 运行时码率自适应：仅针对 DeX 主屏推流，交付吞吐持续低于编码器实测发送码率时下调。
                if (dexActive && running && id > 0 && recovery == null && !MapController.switchingVideoSource) {
                    val c = caster
                    if (c != null) {
                        if (abrCaster !== c) {
                            abrCaster = c
                            abrPolicy.resetForNewEncoder()
                            peakGuard = null
                            lastPeakMeasureAt = 0L
                            resumeRestoreBitrate = 0
                        }
                        // 切屏恢复保护到期后恢复到临时限速前的目标码率。
                        if (resumeRestoreBitrate > streamBitrate && now >= bitrateGuardUntil &&
                            pipeline.active && pipeline.screenOwned == true && pipeline.videoChannelReady &&
                            pipeline.videoStream == "READY") {
                            val target = minOf(resumeRestoreBitrate, streamInitialBitrate)
                            val previous = streamBitrate
                            resumeRestoreBitrate = 0
                            if (c.updateBitrate(target)) {
                                streamBitrate = target
                                bitrateGuardUntil = now + 1_000L
                                log("CARUI-BITCAP: resume-restore bitrate=${previous / 1000}->${target / 1000}kbps")
                            }
                        }
                        if (!abrPolicy.unsupported && streamBitrate > 0 && now >= bitrateGuardUntil) {
                            val snapshotAge = now - snapshotAt.get()
                            val target = if (snapshotAge <= 3_000L && pipeline.active &&
                                pipeline.screenOwned == true && pipeline.videoChannelReady &&
                                pipeline.videoStream == "READY") {
                                abrPolicy.onSample(
                                    now = now,
                                    ackedBytes = pipeline.tcpAckedBytes,
                                    sampleAgeMs = pipeline.tcpSampleAgeMs,
                                    writtenFrames = pipeline.writtenFrames,
                                    tcpState = pipeline.tcpState ?: -1,
                                    currentBitrate = streamBitrate,
                                    measuredSentBps = (c.lastMeasuredKbps * 1_000.0).toLong(),
                                    rttUs = pipeline.tcpRttUs,
                                    deliveryBytesPerSec = pipeline.tcpDeliveryBytesPerSec,
                                    queuedBytes = pipeline.tcpQueuedBytes,
                                    maxBitrate = streamInitialBitrate,
                                )
                            } else null
                            if (target != null && target != streamBitrate) {
                                val previous = streamBitrate
                                val ok = c.updateBitrate(target)
                                if (ok) {
                                    streamBitrate = target
                                    resumeRestoreBitrate = 0
                                    peakGuard?.resetRecovery()
                                    lastPeakMeasureAt = c.lastMeasureAtMs
                                    log("CARUI-ABR: bitrate=${previous / 1000}->${target / 1000}kbps " +
                                        "trigger=${abrPolicy.lastTrigger} " +
                                        "delivery=${abrPolicy.lastDeliveryBps / 1000}kbps " +
                                        "sent=${c.lastMeasuredKbps.toInt()}kbps " +
                                        "ratio=${"%.2f".format(abrPolicy.lastRatio)} " +
                                        "rttMs=${pipeline.tcpRttUs?.div(1000) ?: "na"} " +
                                        "outqKB=${pipeline.tcpQueuedBytes?.div(1024) ?: "na"} " +
                                        "sampleAgeMs=${pipeline.tcpSampleAgeMs}")
                                } else {
                                    abrPolicy.markUnsupported()
                                    log("CARUI-ABR: runtime bitrate update rejected target=${target / 1000}kbps; " +
                                        "keep ${previous / 1000}kbps")
                                }
                            }
                        }
                        // 实测 1 秒窗口超过上限时，对新产生的统计样本做带容差的连续判定：
                        // 启动首秒 I 帧突发/正常抖动不会触发降档；连续两个样本真正越界才小幅
                        // 下调，并在稳定一段时间后只回收保护自己砍掉的额度。
                        val measureAt = c.lastMeasureAtMs
                        if (measureAt != 0L && measureAt != lastPeakMeasureAt) {
                            lastPeakMeasureAt = measureAt
                            if (pipeline.active && pipeline.screenOwned == true && pipeline.videoChannelReady &&
                                pipeline.videoStream == "READY" && now >= bitrateGuardUntil &&
                                streamInitialBitrate > 0 && streamBitrate > 0 && c.lastMeasuredKbps > 0.0) {
                                val guard = peakGuard ?: DexStreamPolicy.PeakBitrateGuard(
                                    ceilingKbps = streamInitialBitrate / 1000.0,
                                    minBitrate = minStreamBitrate,
                                ).also { peakGuard = it }
                                val target = guard.onMeasure(now, streamBitrate, c.lastMeasuredKbps)
                                if (target != null && target != streamBitrate) {
                                    val previous = streamBitrate
                                    val ok = c.updateBitrate(target)
                                    if (ok) {
                                        streamBitrate = target
                                        resumeRestoreBitrate = 0
                                        bitrateGuardUntil = now + 6_000L
                                        val reason = if (target > previous) "recover" else "peak"
                                        log("CARUI-BITCAP: reason=$reason measured=${c.lastMeasuredKbps.toInt()}kbps " +
                                            "ceiling=${(streamInitialBitrate / 1000)}kbps " +
                                            "bitrate=${previous / 1000}->${target / 1000}kbps holdMs=6000")
                                    }
                                }
                            }
                        }
                    }
                }
                val deferHomeRepair = privateHomeUnavailable && sourcePage.map && originalService === userService && pending
                if ((pending || stalled || retryFrame || encoderFatal != null) &&
                    recovery == null && mainAlive && now >= retryAt &&
                    !MapController.switchingVideoSource && !deferHomeRepair) {
                    val stalledSource = !pending
                    val encoderRecovery = encoderFatal != null && stalledSource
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
                                    val fatalNow = if (encoderRecovery) caster?.fatalEncoderError else null
                                    val fatalStillActive = fatalNow != null && running
                                    if (running == retryFrame || displayId != id ||
                                        (!fatalStillActive && !videoOnline(latest, checkedAt)) ||
                                        MapController.switchingVideoSource || MapController.touchPageStamp() != sourcePage ||
                                        latest.generation != pipeline.generation ||
                                        latest.rebuilds != pipeline.rebuilds ||
                                        (!fatalStillActive && latest.sourceUnits != pipeline.sourceUnits)) return@start null
                                    if (privateHome != null && !keyguardShowing && !sourcePage.map) {
                                        privateFallbackTicket = ticket
                                    }
                                    frameRestartStarted = true
                                    val reason = if (fatalStillActive) "encoder_error" else "frame_stall"
                                    log("recovery rebuilding source reason=$reason retry=$retryFrame oldDisplayId=$id " +
                                        "sourceUnits=${latest.sourceUnits} writtenFrames=${latest.writtenFrames} " +
                                        "fatal=${fatalNow ?: "none"}")
                                    stopForRecovery(keepAudio = true, preserveDesktop = true)
                                    startLocked(app, ticket, attempt, keepAudio = true, current = ::active)
                                }
                            } else {
                                log("recovery rebuilding source oldDisplayId=$id")
                                lifecycle.restart(ticket, ::active, { stopForRecovery() }) {
                                    if (privateHomeUnavailable) privateFallbackTicket = ticket
                                    startLocked(app, ticket, attempt, preserveAudioRecovery = true, current = ::active)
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
            restorePhysicalPanel("monitor_finally")
            if (monitorWake === wakeMonitor) monitorWake = null
            activityDiagnostics.cancel()
            activitySamples.close()
            recovery?.cancel()
            if (registered) runCatching { app.unregisterReceiver(receiver) }
        }
    }

    /**
     * 桌面状态守护：从任务栏点应用、或按返回回到桌面时同步“桌面是否在前”，
     * 供任务栏手势和鼠标点击判定使用。
     */
    private fun shortActivity(activity: String?): String? {
        if (activity.isNullOrBlank()) return null
        val component = activity.substringAfter('/').substringBefore(' ').trim()
        return component.substringAfterLast('.').ifEmpty { component.take(40) }
    }

    private suspend fun watchDexDesktop(context: Context, id: Int) {
        var lastStateKey: String? = null
        var geo: Triple<Int, Int, Int>? = null
        // taskId -> (边界签名, 最近一次尝试时间, 同签名已尝试次数)。resize 后系统可能延迟一拍才刷新
        // mBounds；若任务拒绝 resize，边界永远不变，没有护栏会每 350ms 重复执行 am task resize。
        val fitAttempts = HashMap<Int, Triple<String, Long, Int>>()
        // 用户开启后自动以全屏拉起所选地图（高德/百度）：只拉起一次，用户关闭后不再反复拉起。
        var autoMapDone = false
        var autoMapSeen = false
        var autoMapAttempts = 0
        var autoMapNextAttemptAt = 0L
        var autoMapLaunchedAt = 0L
        var autoMapBoundPkg: String? = null
        // 从手机主屏迁到副屏的旧任务会保留 600dpi 布局（微信只剩标题栏+底栏），
        // 检测到密度失配后冷启动重建；按包记录次数与时间，避免反复重启。
        val staleDensityAttempts = HashMap<String, Int>()
        val staleDensityFixedAt = HashMap<String, Long>()
        // 损坏 fullscreen（实际 bounds 是带偏移的小自由窗，如锁屏启动微信）→ 解锁后冷启动自愈计数。
        val corruptFullscreenAttempts = HashMap<String, Int>()
        val corruptFullscreenFixedAt = HashMap<String, Long>()
        var lastTaskDiagKey: String? = null
        var displayDpi: Int? = null
        var nextOverlayCheck = 0L
        var nextTaskCheck = 0L
        var lastTouchSeen = 0L
        var lastOverlayRefreshAt = 0L
        var seenRefreshSerial = DexDisplayState.taskRefreshSerial
        var manualRefreshUntil = 0L
        var lastFreeformMaskKey = ""
        var overlay = ProjectedActivityDiagnostics.OverlayState()
        var lastWallpaperSig: String? = null
        var lastWallpaperCheckAt = 0L
        var lastWallpaperDesktop: Boolean? = null
        var lastWallpaperFreeformMasks: List<DexDisplayState.WindowBounds> = emptyList()
        while (running && displayId == id) {
            val now = android.os.SystemClock.uptimeMillis()
            val refreshSerial = DexDisplayState.taskRefreshSerial
            if (refreshSerial != seenRefreshSerial) {
                // 锁屏/解锁等外部状态变化：不等 12s 空闲间隔，立刻重新读任务栈和窗口 Z 序。
                seenRefreshSerial = refreshSerial
                manualRefreshUntil = now + 4_000L
                nextTaskCheck = 0L
                nextOverlayCheck = 0L
            }
            val touchStamp = lastDexTouchAt
            if (touchStamp != lastTouchSeen) {
                lastTouchSeen = touchStamp
                // 用户一触摸立即唤醒下一次轮询，不因空闲 1.5s 间隔延迟面板/多任务状态刷新。
                nextTaskCheck = 0L
                nextOverlayCheck = 0L
            }
            if (now < nextTaskCheck) {
                kotlinx.coroutines.delay(120)
                continue
            }
            val recentlyTouched = now - lastDexTouchAt < 4_000L || now < manualRefreshUntil
            // 空闲时不再 1.5s 跑一次过滤 dumpsys（实测单次 300~700ms）：导航/听歌时 4s 一次足够
            // 发现应用切换/桌面状态，触摸后仍保持 350ms 快速跟随。
            // 12s 空闲间隔进一步减少停在导航/视频页时的 Shizuku shell 唤醒；任何车机触摸都会
            // 立即把 nextTaskCheck 清零，不会拖慢交互反馈。
            nextTaskCheck = now + if (recentlyTouched) 350L else 12_000L
            val snapshot = runCatching { DexWindowControl.taskSnapshotFast(id) }.getOrNull()
            val fastTask = snapshot?.top
            // 过滤后的 activity dump 已带顶层 Activity；仅在命令失败时回退完整 dump 一次。
            val fallbackTask: DexWindowControl.DeckTask? = if (fastTask == null) {
                runCatching { DexWindowControl.topTask(id) }.getOrNull()?.let { top ->
                    DexWindowControl.DeckTask(
                        taskId = top.taskId ?: -1,
                        packageName = top.packageName.orEmpty(),
                        right = 0,
                        bottom = 0,
                        activity = top.activity,
                    )
                }
            } else null
            val currentTask: DexWindowControl.DeckTask? = fastTask ?: fallbackTask
            val pkg = currentTask?.packageName
            val activity = currentTask?.activity
            val isLauncher = pkg == DexWindowControl.LAUNCHER_PACKAGE
            DexDisplayState.setHomeBackdrop(isLauncher)
            // 三星 DeX 的多任务中心（Task Switcher）与通知/快捷设置/媒体面板（launcher Pot）
            // 都是覆盖窗口，不会进入 Activity 任务栈：应用可能仍在最上层，但视觉和触摸已被
            // 覆盖窗口接管。必须在应用前台也轮询窗口列表，否则通知栏盖在应用上时底部区域会被
            // 误当任务栏、多任务中心状态也会被清掉。空闲时不轮询，避免每 650ms 扫 180KB dump。
            if (recentlyTouched && now >= nextOverlayCheck) {
                nextOverlayCheck = now + 450L
                try {
                    overlay = DexWindowControl.overlayState(id)
                    lastOverlayRefreshAt = android.os.SystemClock.uptimeMillis()
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    // 保留上一次面板/窗口状态，下一拍再试。
                }
            }
            val taskSwitcher = overlay.taskSwitcher
            val recents = (isLauncher && activity?.contains("RecentsActivity", ignoreCase = true) == true) ||
                taskSwitcher
            val notificationShade = !taskSwitcher && overlay.notificationShade
            DexDisplayState.setOverlays(notificationShade, taskSwitcher)
            // 多任务中心的开关状态自己也要记账：dump 偶发滞后时不能把“刚打开”判成“没打开”。
            // 只有顶层确定已经不是多任务中心（应用或桌面在前）且已过去 1.2s 才确认收起。
            if (recents) {
                DexDisplayState.markRecentsOpen()
            } else if (DexDisplayState.recentsOpenedForMs > 1_200L) {
                DexDisplayState.markRecentsClosed()
            }
            val desktopByActivity = isLauncher && !recents && !notificationShade
            // 锁屏/多窗口后任务栈里旧应用可能仍标 visible=true；窗口列表按真实 Z 序给出
            // 最上面的应用窗口是不是桌面。只在窗口列表刚刷新过时采用，避免旧值覆盖新状态。
            val desktopFromWindow = overlay.desktopInFront.takeIf {
                lastOverlayRefreshAt > 0L && now - lastOverlayRefreshAt <= 1_500L
            }
            // 多任务中心/通知面板盖在最上层时，无论底下窗口是谁都不能按桌面抠黑，
            // 也不能让 setDesktopVisible(true) 把面板状态提前清掉。
            val desktop = if (recents || notificationShade) false else (desktopFromWindow ?: desktopByActivity)
            val stateKey = "$pkg|${activity.orEmpty()}|desktop=$desktop|winDesktop=${desktopFromWindow ?: "?"}|" +
                "shade=$notificationShade|switcher=$taskSwitcher"
            val stateChanged = !pkg.isNullOrEmpty() && stateKey != lastStateKey
            if (stateChanged) {
                lastStateKey = stateKey
                DexCarRepo.log(
                    "DEX: 副屏最上层=$pkg activity=${shortActivity(activity) ?: "?"} " +
                        "desktop=$desktop winDesktop=${desktopFromWindow ?: "?"} " +
                        "recents=$recents shade=$notificationShade switcher=$taskSwitcher " +
                        "fallback=${fastTask == null}",
                )
            }
            // 桌面/应用切换时立即按新的 key 重绘壁纸合成层；静止画面不会再来帧回调。
            // 自由窗口拖动/最大化时只把所有可见窗口矩形之外的黑底抠透明，窗口内部保持不透明。
            val rawFreeform = when {
                desktop || isLauncher -> null
                fastTask == null -> DexDisplayState.freeformBounds
                currentTask == null -> null
                currentTask.mode == "freeform" &&
                    currentTask.right > currentTask.left && currentTask.bottom > currentTask.top ->
                    DexDisplayState.WindowBounds(
                        currentTask.left, currentTask.top, currentTask.right, currentTask.bottom,
                    )
                else -> null
            }
            // 除了顶层自由窗口，DeX 里仍可见的其它自由窗口也必须保留不透明，
            // 否则壁纸合成器会把下层窗口当桌面黑底一起抠掉（看起来像被切后台）。
            val rawMasks: List<DexDisplayState.WindowBounds> = when {
                desktop || isLauncher || currentTask == null || rawFreeform == null -> emptyList()
                fastTask == null -> listOf(rawFreeform)
                else -> {
                    val others = snapshot?.visibleFreeforms.orEmpty()
                        .filter {
                            it.taskId != currentTask.taskId && it.mode == "freeform" &&
                                it.right > it.left && it.bottom > it.top
                        }
                        .map { DexDisplayState.WindowBounds(it.left, it.top, it.right, it.bottom) }
                    (listOf(rawFreeform) + others).distinct()
                }
            }
            val maskKey = if (rawFreeform == null || currentTask == null) {
                ""
            } else {
                buildString {
                    append(currentTask.taskId)
                    snapshot?.visibleFreeforms.orEmpty().forEach {
                        if (it.taskId != currentTask.taskId) append(',').append(it.taskId)
                    }
                }
            }
            val maskStructureChanged = maskKey.isNotEmpty() && maskKey != lastFreeformMaskKey
            if (maskStructureChanged) {
                DexDisplayState.bumpMaskTransition()
            }
            lastFreeformMaskKey = maskKey
            // 自由窗口自绘标题栏：先在顶部让出 40px 左右作为拖动条/全屏按钮，再把它画进合成器。
            // 通知面板/多任务中心盖在最上层时隐藏标题栏，避免画到系统面板上面。
            var masks = rawMasks
            val chromeAllowed = rawFreeform != null && !notificationShade && !taskSwitcher && !recents
            if (chromeAllowed && fastTask != null && currentTask != null) {
                if (geo == null) {
                    geo = runCatching {
                        DexWindowControl.geometry(context, id, dexTaskbarHeight)
                    }.getOrNull()
                }
                val g = geo
                val synced = if (g != null) {
                    runCatching {
                        DexWindowChrome.syncTask(context, currentTask, g.first, g.second, g.third)
                    }.getOrNull() ?: rawFreeform
                } else {
                    rawFreeform
                }
                if (synced.right > synced.left && synced.bottom > synced.top) {
                    masks = listOf(synced) + rawMasks.drop(1)
                }
            } else {
                DexWindowChrome.hide(
                    when {
                        desktop || isLauncher -> "desktop"
                        notificationShade -> "notification_shade"
                        taskSwitcher || recents -> "recents"
                        rawFreeform == null -> "not_freeform"
                        else -> "chrome_unavailable"
                    },
                )
            }
            // 状态切换顺序保证合成器任何一帧都不会同时看到“桌面不可见 + 无自由窗口蒙版”：
            // 进桌面先置 desktopVisible 再清蒙版；进应用先写蒙版再置 desktopVisible=false。
            if (stateChanged && desktop) DexDisplayState.setDesktopVisible(true)
            DexDisplayState.setFreeformWindows(masks)
            if (stateChanged && !desktop) DexDisplayState.setDesktopVisible(false)
            val wallpaperComp = dexWallpaper
            if (wallpaperComp != null) {
                if (lastWallpaperDesktop != desktop || lastWallpaperFreeformMasks != masks ||
                    maskStructureChanged) {
                    lastWallpaperDesktop = desktop
                    lastWallpaperFreeformMasks = masks
                    wallpaperComp.requestRender()
                }
                // 壁纸被用户在系统 DeX 桌面里改掉后，20 秒内同步一次（签名不变不重新解码）。
                if (now - lastWallpaperCheckAt >= 20_000L) {
                    lastWallpaperCheckAt = now
                    val sig = runCatching { DexWallpaperCompositor.wallpaperSignature(context) }.getOrNull()
                    if (sig != null && sig != lastWallpaperSig) {
                        val first = lastWallpaperSig == null
                        lastWallpaperSig = sig
                        if (!first) {
                            val wp = runCatching { DexWallpaperCompositor.loadWallpaper(context) }.getOrNull()
                            wallpaperComp.setWallpaper(wp)
                            DexCarRepo.log("DEX: 壁纸刷新 sig=$sig has=${wp != null}")
                        }
                    }
                }
            }
            // 连接后自动打开所选地图（高德/百度）：以标准全屏拉起，只拉起一次；
            // 拉起后若地图已在前台（例如热重建保留任务）则直接记为完成，不再 resize/固定位置。
            // 用户在连接中切换地图/关闭时重置尝试状态，切到另一款地图会立即重新拉起。
            val autoMapApp = SettingsStore.dexAutoMapApp
            val autoMapPkg = DexAutoMap.packageFor(autoMapApp)
            if (autoMapPkg != autoMapBoundPkg) {
                autoMapBoundPkg = autoMapPkg
                autoMapDone = false
                autoMapSeen = false
                autoMapAttempts = 0
                autoMapNextAttemptAt = 0L
                autoMapLaunchedAt = 0L
            }
            // am start 返回成功但进程闪退/启动被拒时，桌面仍在最前，4s 后再补拉，最多 3 次。
            // 一旦地图真的出现过（autoMapSeen），用户之后手动关闭回到桌面绝不再次拉起。
            if (autoMapPkg != null) {
                if (pkg == autoMapPkg) {
                    autoMapDone = true
                    autoMapSeen = true
                } else {
                    val mayLaunch = !autoMapDone && now >= autoMapNextAttemptAt
                    val missed = autoMapDone && !autoMapSeen && autoMapLaunchedAt > 0L &&
                        now - autoMapLaunchedAt >= 4_000L
                    if (desktop && autoMapAttempts < 3 && (mayLaunch || missed)) {
                        autoMapAttempts++
                        val launched = runCatching { DexAutoMap.launch(id, autoMapPkg) }
                            .getOrElse { e ->
                                DexAutoMap.LaunchResult(false, false, "launch exception ${e.message}")
                            }
                        DexCarRepo.log(
                            "DEX: 自动打开${DexAutoMap.labelFor(autoMapApp)} attempt=$autoMapAttempts " +
                                "started=${launched.started} notInstalled=${launched.notInstalled} ${launched.detail}",
                        )
                        if (launched.started) {
                            autoMapDone = true
                            autoMapLaunchedAt = now
                            autoMapNextAttemptAt = now + 4_000L
                            // 刚拉起地图不用等 12s 空闲轮询，下一拍就套上自由窗口和标题栏。
                            nextTaskCheck = 0L
                        } else if (launched.notInstalled) {
                            autoMapDone = true
                        } else {
                            autoMapNextAttemptAt = now + 2_500L
                        }
                    }
                }
            }
            // 只有轻量解析成功的任务才带真实 taskId/边界，可执行 fitTask；完整 dump 回退仅用于状态判断。
            if (fastTask != null && currentTask != null && pkg != null && pkg.isNotEmpty() &&
                pkg != DexWindowControl.LAUNCHER_PACKAGE && pkg != context.packageName) {
                if (geo == null) {
                    geo = runCatching {
                        DexWindowControl.geometry(context, id, dexTaskbarHeight)
                    }.getOrNull()
                }
                geo?.let { g ->
                    val nowTs = android.os.SystemClock.uptimeMillis()
                    if (DexWindowControl.isCorruptedFullscreenTask(currentTask, g.first, g.second)) {
                        val key = currentTask.packageName
                        val tries = corruptFullscreenAttempts[key] ?: 0
                        val lastFixed = corruptFullscreenFixedAt[key] ?: 0L
                        val locked = context.getSystemService(KeyguardManager::class.java)
                            ?.let { it.isKeyguardLocked || it.isDeviceLocked } ?: false
                        if (!locked && tries < 2 && nowTs - lastFixed > 20_000L) {
                            corruptFullscreenAttempts[key] = tries + 1
                            corruptFullscreenFixedAt[key] = nowTs
                            DexCarRepo.log(
                                "DEX: 检测到损坏全屏任务 pkg=$key task=${currentTask.taskId} " +
                                    "bounds=[${currentTask.left},${currentTask.top}][${currentTask.right},${currentTask.bottom}] " +
                                    "screen=${g.first}x${g.second} mode=${currentTask.mode} → 冷启动自愈 attempt=${tries + 1}",
                            )
                            val result = runCatching { DexWindowControl.relaunchFreshOnDisplay(id, key) }.getOrNull()
                            DexCarRepo.log("DEX: corrupt_fullscreen ${result ?: "relaunch failed pkg=$key"}")
                            fitAttempts.remove(currentTask.taskId)
                        } else if (locked) {
                            DexCarRepo.log(
                                "DEX: 损坏全屏任务等待解锁自愈 pkg=$key task=${currentTask.taskId} " +
                                    "bounds=[${currentTask.left},${currentTask.top}][${currentTask.right},${currentTask.bottom}]",
                            )
                        }
                    } else {
                    if (displayDpi == null) {
                        displayDpi = runCatching {
                            DexWindowControl.displayDensity(id, g.first, g.second)
                        }.getOrNull()
                    }
                    val taskDiagKey = "${currentTask.taskId}:${currentTask.packageName}"
                    if (taskDiagKey != lastTaskDiagKey) {
                        lastTaskDiagKey = taskDiagKey
                        DexCarRepo.log(
                            "DEX: 顶层任务 pkg=$pkg task=${currentTask.taskId} act=${currentTask.activity} " +
                                "dpi=${currentTask.densityDpi} fixedRot=${currentTask.fixedRotationWidth}x${currentTask.fixedRotationHeight} " +
                                "displayChanged=${currentTask.displayChangedWithoutRestart} displayDpi=$displayDpi",
                        )
                    }
                    val staleDensity = DexWindowControl.isStaleTask(
                        currentTask, displayDpi ?: 0, g.first, g.second,
                    )
                    val staleTries = staleDensityAttempts[pkg] ?: 0
                    val staleLast = staleDensityFixedAt[pkg] ?: 0L
                    if (staleDensity && staleTries < 3 && nowTs - staleLast > 20_000L) {
                        // 跨显示迁移的旧任务不重建布局：冷启动重建一个按副屏密度渲染的新任务。
                        staleDensityAttempts[pkg] = staleTries + 1
                        staleDensityFixedAt[pkg] = nowTs
                        DexCarRepo.log(
                            "DEX: 任务跨屏未重建 pkg=$pkg task=${currentTask.taskId} " +
                                "taskDpi=${currentTask.densityDpi} fixedRotDpi=${currentTask.fixedRotationTransformDpi} " +
                                "displayChanged=${currentTask.displayChangedWithoutRestart} displayDpi=$displayDpi → 冷启动重建 " +
                                "attempt=${staleTries + 1}",
                        )
                        val result = runCatching { DexWindowControl.relaunchFreshOnDisplay(id, pkg) }.getOrNull()
                        DexCarRepo.log("DEX: ${result ?: "relaunch failed pkg=$pkg"}")
                        fitAttempts.remove(currentTask.taskId)
                    } else {
                        if (!staleDensity) {
                            // 重建后的新任务已恢复正常：清掉该包计数，用户下次再从手机屏迁移过来时还能再修一次。
                            staleDensityAttempts.remove(pkg)
                            staleDensityFixedAt.remove(pkg)
                        }
                        // 全屏任务由 fitTask 直接跳过（系统任务栏 inset 让位）；freeform 任务已交给
                        // DexWindowChrome 自绘标题栏/最大化/拖动，这里不再重复 resize 抢边界。
                        val signature = "${currentTask.right}x${currentTask.bottom}@${currentTask.mode}"
                        if (!DexWindowChrome.isDecorated(currentTask.taskId)) {
                            val matched = fitAttempts[currentTask.taskId]?.takeIf { it.first == signature }
                            val coolingDown = matched != null && nowTs - matched.second < 1_200L
                            val exhausted = matched != null && matched.third >= 3
                            if (!coolingDown && !exhausted) {
                                val tries = if (matched != null) matched.third + 1 else 1
                                fitAttempts[currentTask.taskId] = Triple(signature, nowTs, tries)
                                runCatching { DexWindowControl.fitTask(currentTask, g.first, g.second, g.third) }
                                    .getOrNull()?.let { DexCarRepo.log("DEX: $it") }
                            }
                            if (fitAttempts.size > 16) {
                                fitAttempts.keys.retainAll(setOf(currentTask.taskId))
                            }
                        }
                    }
                    }
                }
            }
            // 轻量睡眠，触摸可立即唤醒；真正的 dumpsys 轮询按 nextTaskCheck 节流。
            kotlinx.coroutines.delay(120)
        }
    }

    /** DeX 通道的热档前基础码率：720p 8Mbps（50fps+ 10Mbps），更高分辨率按像素×帧率缩放。 */
    internal fun dexBaseBitrate(plan: io.github.q1029436821.dexcar.settings.VideoEncodingPlan): Int =
        DexStreamPolicy.dexBaseBitrate(plan.width, plan.height, plan.fps)

    private suspend fun startLocked(
        context: Context,
        ticket: Long,
        attempt: Long,
        keepAudio: Boolean = false,
        preserveAudioRecovery: Boolean = keepAudio,
        current: () -> Boolean,
    ): String {
        if (!current()) return "会话已停止，取消界面启动"
        val engineToken = if (independentFrameSink == null) RustCoreBridge.nativeVoiceKeyToken() else 0L
        if (!current() || (independentFrameSink == null && engineToken == 0L)) return "会话已停止，取消界面启动"
        val desiredCodec = SettingsStore.preferredVideoCodec
        val configuredFps = SettingsStore.videoFps
        val dex = SettingsStore.dexMode
        // 车机自适应：分辨率优先跟随车机 /info 声明（或上次成功连接的画布），
        // 其次是用户在设置里显式选择的档位；不再按车型写死 720P/60Hz。
        val dexRefresh = SettingsStore.dexRefresh
        val declaredMaxFps = SettingsStore.receiverMaxFps
        val dexFpsCap = SettingsStore.dexFpsCap
        val baseDexFps = DexStreamPolicy.effectiveDexFps(dexRefresh, declaredMaxFps)
        val lowPower = dex && SettingsStore.lowPowerVideo
        // 统一帧率：默认 30FPS 稳态（可切 60FPS，仍受车机 /info 上限约束），低功耗 20FPS 优先；
        // 虚拟屏 refresh、编码器 plan.fps 与 Rust 配置使用同一个 dexFps。
        val dexFps = if (dex) {
            DexStreamPolicy.dexActiveFps(dexRefresh, declaredMaxFps, lowPower, dexFpsCap)
        } else baseDexFps
        val engineRequestedFps = if (dex) dexFps else configuredFps
        val refreshHz = if (dex) dexFps else 60
        val requested = if (dex) {
            val w = SettingsStore.videoWidth.coerceIn(1280, 3840)
            val h = SettingsStore.videoHeight.coerceIn(720, 2160)
            // 逻辑密度按短边等比换算并预留 56px 任务栏（720p=170、1080p=270、1440p=360），
            // 让任务栏之上的有效窗口最短边仍 ≥600dp，避免微信等应用退回手机布局；
            // 同时放大三星 DeX 桌面小组件字体，避免 160dpi 下文字偏小。
            val dpi = DexDisplayDensity.forDisplay(w, h)
            VideoEncodingPlan.fit(w, h, dexFps, maxFps = 120).copy(densityDpi = dpi)
        } else SettingsStore.encodingPlan
        val limited = SettingsStore.receiverMaxFps != null
        if (running && (caster?.preferredCodec != desiredCodec || videoEncoding?.requested != requested ||
                caster?.receiverRateLimited != limited)) {
            DexCarRepo.log("CARUI: rebuilding home/map encoders codec=$desiredCodec target=${requested.width}x${requested.height}@${requested.fps}")
            // The encoder changes, but playback capture and its mix fallback still belong to this session.
            stopLocked(keepAudio = true)
        }
        if (running) {
            val home = checkNotNull(caster)
            val trace = MainScreenFirstFrame.home(attempt, engineToken, ticket, reuse = true)
            if (!MapController.rebindVideoEngine(home, engineToken, trace, current)) {
                return "会话已停止，取消界面启动"
            }
            trace?.log("home_reused", "homeDisplay=$displayId mapActive=${MapController.mapActive} canvas=${width}x$height")
            // A new native engine also needs the touch callback again.
            if (independentFrameSink == null) {
                installTouchListener(engineToken)
                main.post {
                    if (current() && caster === home && !MapController.mapActive) CarHomeWindow.current?.refreshFrame()
                }
            }
            if (!keepAudio) CarAudioCapture.start(context, independentAudioSink)
            scope.launch {
                kotlinx.coroutines.delay(900)
                MapController.refreshVideoSize(home, engineToken, current)
            }
            return "已经在跑（display=$displayId，已重新上报 ${width}x$height）"
        }
        var lastError: Exception? = null
        var encoder = ""
        var realtimeGuaranteed = false
        var chosenBitrate = 0
        for ((candidate, codec, mode, support) in requested.encoderAttempts(desiredCodec, VideoHardwareCapabilities::encoderSupport)) {
            if (!current()) return "会话已停止，取消编码启动"
            val baseBitrate = if (dex) dexBaseBitrate(candidate) else candidate.bitrate
            val encodeBitrate = baseBitrate
            chosenBitrate = encodeBitrate
            if (mode == io.github.q1029436821.dexcar.settings.VideoEncoderMode.SOFTWARE_ONLY) {
                DexCarRepo.log("CARUI: 硬件编码档已耗尽，启用软件 H.264 兜底 " +
                    "${candidate.width}x${candidate.height}@${candidate.fps}")
            }
            val next = SpikeCaster(width = candidate.width, height = candidate.height, fps = candidate.fps,
                bitrate = encodeBitrate, tag = TAG, preferredCodec = desiredCodec, receiverRateLimited = limited,
                independentOutput = if (isYadeaSource) ::offerYadeaVideo else null,
                encoderMode = mode, engineToken = engineToken, projectionTimestamps = true)
            try {
                encoder = if (support == null) next.startEncoder() else next.startHardwareEncoder(codec, support)
            } catch (e: kotlinx.coroutines.CancellationException) {
                next.stop()
                throw e
            } catch (e: Exception) {
                next.stop()
                lastError = e
                DexCarRepo.log("CARUI: encoder rejected ${candidate.width}x${candidate.height}@${candidate.fps} mode=$mode codec=$codec support=$support error=${e.message}")
                continue
            }
            caster = next
            realtimeGuaranteed = support == HardwareVideoSupport.GUARANTEED
            plan = candidate
            width = candidate.width
            height = candidate.height
            break
        }
        val c = caster ?: throw EncoderFallbackExhausted(lastError)
        DexCarRepo.log("CARUI: ${c.encoderSelfCheckLine()}")
        val trace = MainScreenFirstFrame.home(attempt, engineToken, ticket, reuse = false)
        c.traceFirstFrame(trace)
        DexCarRepo.log("CARUI: dex=$dex refresh=${refreshHz}Hz requested=${requested.width}x${requested.height}@${requested.fps} stream=${width}x${height}@${plan.fps} requested_fps=$engineRequestedFps declared_max_fps=${SettingsStore.receiverMaxFps} fps_cap=$dexFpsCap effective_fps=${requested.fps} base_dex_fps=$baseDexFps thermal=off low_power=$lowPower encoder_fps=${plan.fps} dpi=$DPI bitrate=$chosenBitrate $encoder")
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
        var created: String
        val launch: String?
        if (dex) {
            // One UI 8 上系统 OVERLAY 显示会由 ShellDesktopMode 自动建桌，但系统会同时
            // 在手机主屏弹出可拖动的“叠加视图 #1”预览窗，连接后手机画面被遮挡。
            // 实测 scrcpy --new-display 同款 VirtualDisplay flags（OWN_CONTENT_ONLY +
            // SHOULD_SHOW_SYSTEM_DECORATIONS + TRUSTED + OWN_DISPLAY_GROUP + OWN_FOCUS 等）
            // 只要在建屏前已写入 force_desktop_mode_on_external_displays=1，同样会直接拉起
            // 原生 DeX 桌面（任务栏/壁纸/多任务完整），且完全不会在手机上弹预览窗。
            // 因此默认优先自建 VirtualDisplay，只有它失败时才回退旧的 overlay 镜像路径。
            val clearOverlay = runCatching {
                ShizukuTools.exec("settings put global overlay_display_devices null", 3_000)
            }.getOrNull()
            DexCarRepo.log("DEX: 清理旧 overlay 设置 exit=${clearOverlay?.code}")
            val globalPrep = runCatching { DexDisplay.prepareGlobalSettings() }
                .onFailure { DexCarRepo.log("DEX: Global 预准备异常 ${it.javaClass.simpleName}: ${it.message}") }
                .getOrNull().orEmpty()
            if (globalPrep.isNotBlank()) {
                DexCarRepo.log("DEX: Global 预准备 ${globalPrep.replace('\n', ' ').take(240)}")
            }
            DexCarRepo.log("DEX: 建屏直连 Surface=encoderInput noGl=true size=${width}x${height}@${refreshHz}Hz valid=${surface.isValid}")
            // 虚拟屏没有系统壁纸窗口，桌面背景是纯黑的；先垫一层壁纸合成器，
            // VirtualDisplay 画进合成器的 SurfaceTexture，再由 GL 把壁纸铺在 DeX 黑底下面。
            var displaySurface = surface
            var wallpaperComp: DexWallpaperCompositor? = null
            val comp = runCatching { DexWallpaperCompositor.create(surface, width, height) }
                .onFailure { DexCarRepo.log("DEX: 壁纸合成创建异常 ${it.javaClass.simpleName}: ${it.message}") }
                .getOrNull()
            if (comp != null) {
                val wp = runCatching { DexWallpaperCompositor.loadWallpaper(context) }.getOrNull()
                if (wp != null) comp.setWallpaper(wp)
                wallpaperComp = comp
                dexWallpaper = comp
                displaySurface = comp.surface
                DexCarRepo.log("DEX: 壁纸合成已接入 wallpaper=${wp != null} surface=${displaySurface.isValid}")
            } else {
                DexCarRepo.log("DEX: 壁纸合成不可用，退回直连编码器")
            }
            val displayDpi = runCatching {
                DexDisplay.targetDensity(baseDpi = DPI, shortSide = minOf(width, height))
            }.getOrDefault(DPI)
            created = SpikeShell.createDisplay(
                displaySurface, width, height, displayDpi,
                SpikeShell.DEX_PUBLIC_FLAG, "dexcar-dex", refreshHz = refreshHz,
            )
            val virtualOk = created.startsWith("OK id=")
            dexOverlayNative = false
            DexCarRepo.log("DEX: virtual display result=$created dpi=$displayDpi baseDpi=$DPI")
            if (!virtualOk) {
                // 兼容旧 ROM / 自建虚拟屏仍被系统拒绝时的回退路径（会使用系统 OVERLAY 显示）。
                created = SpikeShell.createOverlayMirrorDisplay(
                    displaySurface, width, height, displayDpi, "dexcar-dex", refreshHz,
                )
                dexOverlayNative = created.startsWith("OK id=")
                DexCarRepo.log("DEX: overlay mirror fallback result=$created")
            }
            val id = homeId(created)
            if (id <= 0) {
                // 建屏失败时 dexActive 仍为 false，stopLocked 不会还原 Global 开关；
                // 必须在这里立即还原 prepareGlobalSettings 写入的开关，否则手机会一直
                // 停留在“外接屏强制桌面模式”，直到下一次成功连接的 restoreStale 才兜底。
                runCatching { DexDisplay.restore() }
                    .onFailure { DexCarRepo.log("DEX: 建屏失败后恢复系统设置失败 ${it.message}") }
                if (dexWallpaper === wallpaperComp) dexWallpaper = null
                wallpaperComp?.let { releaseComp -> runCatching { releaseComp.release() } }
                c.stop()
                caster = null
                return "shell 建屏失败: $created（bind=$bind）"
            }
            displayId = id
            shellHomeDisplayId = id
            displayService = boundService
            dexActive = true
            // 旧记录已由建屏前的 DexDisplay.prepareGlobalSettings() 内部 restoreStale 处理；
            // 这里绝不能再次 restoreStale，否则会把刚记录/写入的本次会话 Global 开关当成残留立刻还原。
            DexScreen.enter(restoreStale = false)
            val prepared = DexDisplay.prepare(
                id, baseDpi = DPI, shortSide = minOf(width, height), densityPrepared = true,
            )
            dexWallpaper?.let { comp -> DexCallOverlay.start(context, comp, width, height) }
            dexTaskbarHeight = runCatching { DexWindowControl.taskbarHeight(context, id) }.getOrDefault(0)
            DexCarRepo.log(
                "DEX: display=$id ${width}x$height dpi=$DPI refresh=${refreshHz}Hz bitrate=$chosenBitrate " +
                    "taskbar=$dexTaskbarHeight prepare=$prepared",
            )
            launch = prepared
            // 桌面状态守护在 running=true 后启动：本类 scope 使用 Dispatchers.IO，
            // 若在这里先 launch，IO 线程可能在 running 置 true 前就检查到 false 并直接退出，
            // 导致 desktopVisible 永远停在 prepare() 的 true。
        } else {
            // Reclaim dead encoder displays without destroying the retained navigation task.
            MapPreview.init(context)
            MapPreview.prepareProjection(ticket, trace)
            // Probe the shell display capabilities before any display can feed this encoder.
            created = SpikeShell.createDisplay(null, width, height, DPI, 0, "dexcar-d1")
            shellHomeDisplayId = homeId(created)
            displayService = boundService
            launch = startHomeDisplay(context, c, surface, created, ticket, current)
            if (launch == null) {
                trace?.log("home_attach_failed", "shellDisplay=$shellHomeDisplayId")
                stopLocked(keepAudio, preserveAudioRecovery = preserveAudioRecovery)
                return "shell 建屏失败: $created（bind=$bind）"
            }
            if (!current()) {
                trace?.log("home_cancelled", "homeDisplay=$displayId")
                stopLocked(keepAudio, preserveAudioRecovery = preserveAudioRecovery)
                return "首页启动已取消"
            }
            trace?.log("home_attached", "homeDisplay=$displayId canvas=${width}x$height")
            MapController.init(context, c)
        }
        if (independentFrameSink == null && current()) installTouchListener(engineToken)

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
        streamBitrate = chosenBitrate
        streamInitialBitrate = if (dex) dexBaseBitrate(plan) else chosenBitrate
        val initialActiveFps = plan.fps.coerceIn(1, 120)
        streamFpsPolicy = if (dex) AdaptiveRefreshPolicy(
            maxFps = initialActiveFps,
            idleFps = minOf(IDLE_STREAM_FPS, initialActiveFps),
            inputHoldMs = INTERACTION_HOLD_MS,
            contentHoldMs = CONTENT_HOLD_MS,
            idleConfirmMs = IDLE_CONFIRM_MS,
            downgradeCooldownMs = DOWNGRADE_COOLDOWN_MS,
        ).also { it.noteContentChanged(SystemClock.uptimeMillis()) } else null
        fpsDynamicUnsupported = false
        // 活跃上限只有 30FPS 时不做空闲降帧：实测 qti 编码器会把 KEY_MAX_FPS_TO_ENCODER=10
        // 忽略，实际仍输出 ~28FPS，但每次静止/触摸切换都会 setParameters + setFrameRate，
        // 既省不了多少电又会在触摸瞬间触发一次编码器重配（卡顿/掉帧）。保持恒定 30FPS 更稳。
        fpsIdleDisabled = initialActiveFps <= 30
        fpsAppliedLowPower = lowPower
        fpsLastTarget = initialActiveFps
        fpsLastVerifyUpdateAt = 0L
        fpsLastVerifyTarget = 0
        running = true
        if (dex) scope.launch { watchDexDesktop(context, displayId) }
        // 新编码器启动后主动要一个 IDR（含 SPS/PPS），恢复/首次建屏都无需等下一个关键帧周期。
        runCatching { c.requestSyncFrame() }
        if (!keepAudio) CarAudioCapture.start(context, independentAudioSink)
        // 引擎刚起时 nativeSetVideoSize 可能落在 ENGINE 句柄安装之前；延迟补报一次
        scope.launch {
            kotlinx.coroutines.delay(900)
            MapController.refreshVideoSize(c, engineToken, current)
        }
        // 原来的 acquire(2h) 一过就静默失效，长途驾驶后半程没有常醒锁。续期任务绑定本次会话。
        wakeRenewJob?.cancel()
        val renewGen = displayId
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
        val msg = "启动 ok display=$displayId | ${width}x${height} | $encoder | bind=$bind | create=$created | launch=$launch"
        DexCarRepo.log("CARUI: $msg")
        return msg
    }

    private suspend fun startHomeDisplay(context: Context, encoder: SpikeCaster, surface: android.view.Surface,
                                         result: String, ticket: Long, current: () -> Boolean): String? {
        var shellId = shellHomeDisplayId
        if (current() && privateFallbackTicket != ticket && !SpikeShell.hasHomeDisplayIsolation(result)) {
            encoder.setPushing(false)
            val before = encoder.encodedFrameCount
            val presentation = withContext(Dispatchers.Main.immediate) {
                if (!current()) return@withContext null
                try {
                    CarHomePresentation.open(context.applicationContext, surface, width, height, DPI).also {
                        privateHome = it
                        displayId = it.displayId
                    }
                } catch (error: kotlinx.coroutines.CancellationException) {
                    throw error
                } catch (error: Exception) {
                    DexCarRepo.log("CARUI: 私有首页启动失败 ${error.message}")
                    null
                }
            }
            if (presentation != null) {
                val rendered = awaitProjectionFirstFrame(
                    current = { current() && presentation.active },
                    drawn = { presentation.hasDrawn },
                    encoded = { encoder.encodedFrameCount > before },
                )
                if (rendered && current() && presentation.active) {
                    if (shellId > 0 && SpikeShell.releaseDisplay(shellId).startsWith("OK")) shellHomeDisplayId = -1
                    encoder.setPushing(true)
                    encoder.requestSyncFrame()
                    return "private Presentation"
                }
                withContext(NonCancellable + Dispatchers.Main.immediate) {
                    release("private home trial") { presentation.close() }
                }
                privateHome = null
                displayId = -1
                DexCarRepo.log("CARUI: 私有首页未取得首帧，尝试原首页输出")
            }
            privateFallbackTicket = ticket
        }
        if (!current()) return null
        if (shellId <= 0 || !SpikeShell.updateDisplaySurface(shellId, surface, 0, 0, 0).startsWith("OK")) {
            if (shellId > 0 && !SpikeShell.releaseDisplay(shellId).startsWith("OK")) return null
            if (!current()) return null
            val replacement = SpikeShell.createDisplay(surface, width, height, DPI, 0, "dexcar-d1")
            shellId = homeId(replacement)
            shellHomeDisplayId = shellId
            if (shellId <= 0) DexCarRepo.log("CARUI: shell 首页副屏恢复失败 $replacement")
        }
        if (shellId <= 0 || !current()) return null
        displayId = shellId
        encoder.setPushing(true)
        encoder.requestSyncFrame()
        val component = "io.github.q1029436821.dexcar/" + CarHomeActivity::class.java.name
        val launch = SpikeDisplay.amStartComponentOnDisplay(shellId, component, clearTask = false)
        if (launch.contains(" → exit=0 ")) return launch
        DexCarRepo.log("CARUI: 首页启动失败 $launch")
        return null
    }

    private fun homeId(result: String): Int =
        result.takeIf { it.startsWith("OK id=") }?.removePrefix("OK id=")?.substringBefore(' ')?.toIntOrNull() ?: -1

    fun requestKeyFrame() {
        main.post {
            if (MapController.mapActive) MapController.requestKeyFrame()
            else {
                caster?.requestSyncFrame()
                CarHomeWindow.current?.refreshFrame()
            }
        }
    }

    /**
     * 自建最近任务面板退出后刷新桌面/触摸语义。
     * 面板打开期间 DexDisplayState.desktopVisible 被强制为 false；关闭后若不立刻回读，
     * 回到桌面后的第一下触摸会被当成应用原生触摸而不是桌面鼠标点击。
     */
    internal fun onRecentsPanelClosed(id: Int) {
        if (id <= 0 || !running || id != displayId) return
        scope.launch {
            kotlinx.coroutines.delay(90)
            if (!running || id != displayId) return@launch
            val top = runCatching { DexWindowControl.topTaskFast(id) }.getOrNull() ?: return@launch
            if (!running || id != displayId) return@launch
            DexDisplayState.setOverlays(false, false)
            DexDisplayState.markRecentsClosed()
            val home = DexWindowControl.isLauncherHome(top)
            DexDisplayState.setDesktopVisible(home)
            DexCarRepo.log(
                "DEX: recents panel closed display=$id top=${top.packageName}/" +
                    "${shortActivity(top.activity) ?: "?"} desktop=$home",
            )
        }
    }

    internal fun onConsoleKey(key: CarConsoleKey) {
        val receiver = CarReceiverUi.state.value
        if (!running || (receiver.allowsFocusTransfer && receiver.phoneFocus == false)) return
        // 自建多任务面板打开时，返回键只负责收起面板，不能继续往下发给应用或进入双击退出计数。
        if (key == CarConsoleKey.BACK && dexActive && !MapController.mapActive &&
            (CarRecentsPanel.isOpen(displayId) || CarRecentsOverlay.isOpenFor(displayId))) {
            val target = displayId
            lastDexTouchAt = SystemClock.uptimeMillis()
            scope.launch {
                val closed = if (CarRecentsOverlay.isOpenFor(target)) {
                    CarRecentsOverlay.closeAndAwait(target)
                } else {
                    CarRecentsPanel.closeAndAwait(target)
                }
                DexCarRepo.log("DEX: console back closes recents panel display=$target closed=$closed")
            }
            return
        }
        val target = if (MapController.mapActive) {
            if (key == CarConsoleKey.BACK) {
                MapController.requestExit()
                return
            }
            if (!MapController.fullscreenInputActive) return
            if (MapController.overlayKey(key) || CarReceiverUi.state.value.limits.blockMapApp) return
            MapController.fullscreenDisplayId
        } else {
            if (key == CarConsoleKey.BACK && MapController.cancelPendingFullscreen()) return
            privateHome?.let { home ->
                val expectedId = displayId
                val expectedPage = MapController.touchPageStamp()
                main.post {
                    val current = CarReceiverUi.state.value
                    if (running && privateHome === home && expectedId == displayId && !MapController.mapActive &&
                        expectedPage == MapController.touchPageStamp() &&
                        current.screenOwned != false && (!current.allowsFocusTransfer || current.phoneFocus != false)) {
                        home.dispatchConsoleKey(key)
                    }
                }
                return
            }
            displayId
        }
        if (target <= 0) return
        val result = SpikeShell.consoleKey(target, key.keyCode, key.metaState)
        if (dexActive && target == displayId) lastDexTouchAt = SystemClock.uptimeMillis()
        if (result != "OK") DexCarRepo.log("CARUI: console input $key display=$target $result")
        if (key == CarConsoleKey.BACK && dexActive && target == displayId) {
            val now = SystemClock.uptimeMillis()
            val second = DexBackExitPolicy.isSecondPress(lastDexBackAt, now)
            lastDexBackAt = if (second) 0L else now
            DexCarRepo.log("DEX: back display=$target result=$result second=$second")
            if (second) {
                DexCarRepo.log("DEX: back 双击退出检查 display=$target")
                scope.launch {
                    kotlinx.coroutines.delay(DexBackExitPolicy.SETTLE_DELAY_MS)
                    if (!running || !dexActive || displayId != target) return@launch
                    val context = appCtx
                    if (context == null) {
                        DexCarRepo.log("DEX: back 双击退出跳过：context 为空")
                        return@launch
                    }
                    val closed = DexWindowControl.closeForeground(context, target)
                    DexCarRepo.log("DEX: back 双击退出结果 $closed")
                }
            }
        }
    }

    /**
     * Install the input callback for the currently owned display. Lifecycle changes
     * serialize listener installation with old-display teardown.
     */
    private fun installTouchListener(engineToken: Long) {
        touchListener?.retire()
        val next = CastTouchListener(engineToken, width, height)
        touchListener = next
        RustCoreBridge.setTouchListener(next)
    }

    /**
     * 诊断：把触摸帧送入与车机触摸完全相同的 CastTouchListener.handleDexFrame 路径。
     * 仅供持有 DUMP 权限的 shell（DebugTouchReceiver）使用，不对外暴露。
     */
    internal fun debugInjectTouch(action: Int, x: Int, y: Int): Boolean =
        touchListener?.debugDispatch(action, x, y) ?: false

    private class CastTouchListener(
        private val engineToken: Long,
        private val width: Int,
        private val height: Int,
    ) : RustCoreBridge.TouchListener {
        @Volatile private var retired = false
        /** 任务栏点击后的状态校准任务：只保留最新一次。 */
        @Volatile private var reconcileJob: kotlinx.coroutines.Job? = null
        private val gesture = CarTouchGesture()
        @Volatile private var dexDisplay = 0
        private fun taskbarPx(): Int {
            dexTaskbarHeight.takeIf { it > 0 }?.let { return it }
            // 三星 DeX 原生任务栏窗口固定 fillx56（56px）；实测值拿不到时也按 56px 兜底，
            // 不能用 56dp 估算（1080p 会变成 94px，吞掉底部 40px 应用内容）。
            return 56
        }

        private fun inTaskbar(y: Int): Boolean = height > 0 && y >= height - taskbarPx() - 6

        /** 触摸判定在 DexTouchStateMachine，动作执行与注入结果校验在 DexTouchController。 */
        private val dexInput = object : DexInputExecutor<CarTouchFrame> {
            override fun touch(target: Int, frame: CarTouchFrame, downTime: Long): Boolean {
                val now = SystemClock.uptimeMillis()
                // 一次手势的 DOWN/MOVE/UP 必须共用同一个 downTime，否则系统会把手势拆开。
                val event = frame.obtain(downTime, now)
                return try {
                    // DOWN/MOVE/UP/CANCEL 全部走同一单线程 FIFO 异步队列：
                    // 1) 主线程不再每帧等待跨进程注入完成，快速滑动/连续点击更跟手；
                    // 2) 全部帧同队列保序，避免同步 DOWN 越过排队中的上一手势 UP。
                    val queued = SpikeShell.touchEventAsync(target, event)
                    if (!queued) DexCarRepo.log("DEX: touch display=$target async unavailable")
                    queued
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
                    val result = SpikeShell.mouseClick(target, x, y)
                    if (double) {
                        DexCarRepo.log("DEX: doubleClick(second) display=$target at=$x,$y result=$result")
                    } else {
                        DexCarRepo.log("DEX: mouseClick display=$target at=$x,$y result=$result")
                    }
                }
            }

            private suspend fun currentTop(target: Int): DexWindowControl.DeckTask? {
                val fast = runCatching { DexWindowControl.topTaskFast(target) }.getOrNull()
                if (fast != null && fast.packageName.isNotBlank()) return fast
                val top = runCatching { DexWindowControl.topTask(target) }.getOrNull()
                val pkg = top?.packageName
                if (pkg != null) {
                    return DexWindowControl.DeckTask(
                        taskId = top.taskId ?: fast?.taskId ?: -1,
                        packageName = pkg,
                        right = fast?.right ?: 0,
                        bottom = fast?.bottom ?: 0,
                        activity = top.activity ?: fast?.activity,
                    )
                }
                return fast
            }

            private fun topLabel(task: DexWindowControl.DeckTask?): String {
                if (task == null) return "null"
                val act = CarUiCaster.shortActivity(task.activity) ?: "?"
                return "${task.packageName}/$act"
            }

            /**
             * 回读并二次确认桌面真正在前。
             * 三星多任务切换有转场动画，单次 dump 可能恰好读到旧的 launcher 任务或过渡态，
             * 旧实现把这种“一瞬间 home=true”当成成功，随后音乐/地图又回到前台，用户以为主页键失效。
             *
             * 锁屏/多窗口下 Activity 任务栈会同时把自由窗口和桌面任务标成 visible=true，而
             * `parseTaskSnapshotFromActivities` 为避免桌面排在应用前面误判，固定优先返回可见应用；
             * 因此“桌面已回来但旧自由窗口仍 visible”时这里永远等不到 launcher，旧流程会把所有
             * 兜底全跑一遍（4 秒多），最后甚至用 `am stack remove` 把正在导航的应用任务删掉。
             * 窗口 Z 序最上面的 BASE_APPLICATION 是桌面时才是桌面真的在前，优先用它确认，任务栈仅作兜底。
             */
            private suspend fun desktopInFront(target: Int): Boolean? = runCatching {
                DexWindowControl.overlayState(target).desktopInFront
            }.getOrNull()

            private fun launcherPlaceholder() = DexWindowControl.DeckTask(
                taskId = -1,
                packageName = DexWindowControl.LAUNCHER_PACKAGE,
                right = 0,
                bottom = 0,
                activity = "SecondaryLauncher",
                mode = "fullscreen",
                taskType = "home",
            )

            private suspend fun confirmHome(target: Int, initialWaitMs: Long = 140L): Pair<DexWindowControl.DeckTask?, Boolean> {
                kotlinx.coroutines.delay(initialWaitMs)
                if (desktopInFront(target) == true) {
                    kotlinx.coroutines.delay(180)
                    if (desktopInFront(target) == true) return launcherPlaceholder() to true
                }
                var last = currentTop(target)
                if (!DexWindowControl.isLauncherHome(last)) return last to false
                kotlinx.coroutines.delay(180)
                val second = currentTop(target)
                if (DexWindowControl.isLauncherHome(second)) return second to true
                kotlinx.coroutines.delay(140)
                last = currentTop(target)
                return last to DexWindowControl.isLauncherHome(last)
            }

            private suspend fun overlayState(target: Int): ProjectedActivityDiagnostics.OverlayState =
                runCatching { DexWindowControl.overlayState(target) }
                    .getOrElse {
                        // 读取失败时沿用最近一次成功识别的状态，避免把已打开的多任务中心/通知面板判成无覆盖。
                        ProjectedActivityDiagnostics.OverlayState(
                            taskSwitcher = DexDisplayState.taskSwitcherVisible,
                            notificationShade = DexDisplayState.notificationShadeVisible,
                        )
                    }

            /**
             * 多任务中心可能是 launcher 的 Task Switcher 覆盖窗口（不改变顶层 Activity），
             * 也可能是遗留的 RecentsActivity；两者都要检测，不能只看 top activity。
             */
            private suspend fun recentsVisible(target: Int): Boolean {
                if (CarRecentsPanel.isOpen(target) || CarRecentsOverlay.isOpenFor(target)) return true
                val top = currentTop(target)
                return DexWindowControl.isRecentsTask(top) || overlayState(target).taskSwitcher
            }

            /**
             * 三星 DeX 的 Task Switcher（RecentsActivity）是独立 task，任务栏 Recents 按钮
             * 再点、display 级 BACK/HOME、拉起 SecondaryLauncher 在 One UI 8 上都不会收起它。
             * 实测直接 `am stack remove <taskId>` 移除这个 recents 任务可以立即收起面板：
             * 从桌面打开就回到桌面，从应用里打开就原样露回下面的应用，且下次能正常重新打开。
             */
            /** 在轻量任务 dump 里查找指定副屏的 recents 任务（type=recents 或 RecentsActivity）。 */
            private suspend fun findRecentsTaskId(target: Int): Int {
                val out = runCatching { ShizukuTools.exec(DexWindowControl.TASK_DUMP_COMMAND, 4_000) }.getOrNull()?.out.orEmpty()
                var display = -1
                var currentId = -1
                var currentIsRecents = false
                var found = -1
                fun flush() {
                    if (display == target && currentIsRecents && currentId > 0) found = currentId
                }
                for (line in out.lineSequence()) {
                    val dh = Regex("""^\s*Display #(\d+)""").find(line)
                    if (dh != null) {
                        flush()
                        display = dh.groupValues[1].toIntOrNull() ?: -1
                        currentId = -1
                        currentIsRecents = false
                        continue
                    }
                    val tm = Regex("""^\s*\*\s*Task\{[^}]*#(\d+)""").find(line)
                    if (tm != null) {
                        flush()
                        currentId = tm.groupValues[1].toIntOrNull() ?: -1
                        currentIsRecents = line.contains("type=recents") || line.contains("RecentsActivity", true)
                        continue
                    }
                    if (display == target && line.contains("RecentsActivity", ignoreCase = true)) {
                        currentIsRecents = true
                    }
                }
                flush()
                return found
            }

            private suspend fun removeRecentsTask(target: Int): Boolean {
                val top = currentTop(target)
                val recentsId = findRecentsTaskId(target).takeIf { it > 0 }
                    ?: top?.takeIf { DexWindowControl.isRecentsTask(it) }?.taskId?.takeIf { it > 0 }
                    ?: return false
                val r = runCatching { ShizukuTools.exec("am stack remove $recentsId", 5_000) }.getOrNull()
                // 移除后 recents 任务消失和覆盖窗口消失不是同一帧：实测任务先没、窗口再淡出。
                // 以前固定等 380ms 再要求“任务没了 + 窗口也没了”，经常把已经成功的一次判成失败，
                // 于是上层继续兜底、日志里全是 closed=false。这里改成轮询任务是否消失。
                var remaining = -1
                var after: DexWindowControl.DeckTask? = null
                var closed = false
                for (attempt in 0 until 5) {
                    kotlinx.coroutines.delay(180)
                    remaining = findRecentsTaskId(target)
                    after = currentTop(target)
                    val topRecents = after?.let { DexWindowControl.isRecentsTask(it) } ?: false
                    if (remaining <= 0 && !topRecents) {
                        closed = true
                        break
                    }
                }
                val state = if (closed) overlayState(target) else null
                DexCarRepo.log(
                    "DEX: recents stack-remove display=$target task=$recentsId " +
                        "exit=${r?.code} out=${r?.out?.take(80)} closed=$closed remaining=$remaining " +
                        "topAfter=${topLabel(after)}",
                )
                if (closed) {
                    DexDisplayState.setOverlays(state?.notificationShade ?: false, false)
                    DexDisplayState.markRecentsClosed()
                    DexDisplayState.setDesktopVisible(
                        after?.let { DexWindowControl.isLauncherHome(it) } ?: false,
                    )
                }
                return closed
            }

            /**
             * 关闭多任务中心（Task Switcher）。
             *
             * 自建虚拟屏上它是 launcher 的 Pot 覆盖窗口（不产生 recents task），所以“移除 recents
             * 任务”这条路在真机上经常找不到任务、直接放弃 —— 用户看到的就是“打开了收不回去”。
             * 因此改成一组有序兜底，每步都回读校验，任何一步成功就结束：
             *  1) 再发一次 display 级 APP_SWITCH：launcher 的 Task Switcher 是开关语义，
             *     打开它的那个键同样能关掉它（实测最快，约 260ms）；
             *  2) 若有 recents task 就直接 am stack remove 移除；
             *  3) display 级 BACK / input BACK；
             *  4) 拉起副屏 SecondaryLauncher 让桌面重新接管；
             *  5) 再点一次任务栏 Recents 按钮。
             * 调用方只在“认为多任务中心已打开”时才调用本方法，避免 APP_SWITCH 反而把它打开。
             */
            private suspend fun dismissRecents(target: Int): Boolean {
                // 自建 GL 位图多任务面板：直接清叠加层，无需走系统 Quickstep 的兜底链。
                if (CarRecentsOverlay.isOpenFor(target)) {
                    val closed = CarRecentsOverlay.closeAndAwait(target)
                    DexCarRepo.log("DEX: recents dismiss display=$target via=car_recents_overlay closed=$closed")
                    return closed
                }
                // 旧的 Presentation 多任务面板：
                if (CarRecentsPanel.isOpen(target)) {
                    val closed = CarRecentsPanel.closeAndAwait(target)
                    DexCarRepo.log("DEX: recents dismiss display=$target via=custom_panel closed=$closed")
                    if (closed) {
                        val top = currentTop(target)
                        DexDisplayState.setOverlays(false, false)
                        DexDisplayState.markRecentsClosed()
                        DexDisplayState.setDesktopVisible(DexWindowControl.isLauncherHome(top))
                    }
                    return closed
                }
                // 第一优先用实测唯一可靠的路径：直接移除 recents 任务（真机上移除后立即回桌面/回原应用）。
                if (removeRecentsTask(target)) return true
                val switchKey = runCatching {
                    SpikeShell.consoleKey(target, android.view.KeyEvent.KEYCODE_APP_SWITCH, 0)
                }.getOrDefault("ERR")
                kotlinx.coroutines.delay(260)
                if (!recentsVisible(target)) {
                    markRecentsClosed(target)
                    DexCarRepo.log("DEX: recents dismiss display=$target via=app_switch result=$switchKey")
                    return true
                }
                // APP_SWITCH 是开关语义：如果它反而把多任务中心打开了，就立刻把新出现的 recents 任务移除。
                if (removeRecentsTask(target)) {
                    DexCarRepo.log(
                        "DEX: recents dismiss display=$target via=app_switch+remove result=$switchKey",
                    )
                    return true
                }
                val viaKey = runCatching {
                    SpikeShell.consoleKey(target, android.view.KeyEvent.KEYCODE_BACK, 0)
                }.getOrDefault("ERR")
                kotlinx.coroutines.delay(260)
                if (!recentsVisible(target)) {
                    markRecentsClosed(target)
                    DexCarRepo.log(
                        "DEX: recents dismiss display=$target via=consoleKey result=$viaKey appSwitch=$switchKey",
                    )
                    return true
                }
                val fallback = runCatching {
                    ShizukuTools.exec("input -d $target keyevent KEYCODE_BACK", 4_000)
                }.getOrNull()
                kotlinx.coroutines.delay(260)
                if (!recentsVisible(target)) {
                    markRecentsClosed(target)
                    DexCarRepo.log(
                        "DEX: recents dismiss display=$target via=inputBack result=$viaKey " +
                            "fallbackExit=${fallback?.code} closed=true",
                    )
                    return true
                }
                // 兜底：直接在副屏拉起 SecondaryLauncher，让桌面重新接管焦点/隐藏面板。
                val home = runCatching {
                    ShizukuTools.exec(
                        "am start -a android.intent.action.MAIN -c android.intent.category.SECONDARY_HOME " +
                            "-n com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher " +
                            "--display $target --user 0",
                        6_000,
                    )
                }.getOrNull()
                kotlinx.coroutines.delay(320)
                var closed = !recentsVisible(target)
                var toggleClick: String? = null
                if (!closed) {
                    // 仍开着时再点一次任务栏 Recents 按钮：三星桌面把它当作开关，第二次点击收起面板。
                    val toggleY = (height - taskbarPx() / 2).coerceIn(0, (height - 1).coerceAtLeast(0))
                    toggleClick = runCatching { SpikeShell.mouseClick(target, 53, toggleY) }.getOrDefault("ERR")
                    kotlinx.coroutines.delay(360)
                    closed = !recentsVisible(target)
                }
                if (closed) markRecentsClosed(target)
                DexCarRepo.log(
                    "DEX: recents dismiss display=$target via=fallbacks appSwitch=$switchKey " +
                        "consoleKey=$viaKey backExit=${fallback?.code} homeExit=${home?.code} " +
                        "toggleClick=$toggleClick closed=$closed",
                )
                return closed
            }

            /** 收起成功后同步本地状态，避免下一次点击又按“已打开”去收一次。 */
            private suspend fun markRecentsClosed(target: Int) {
                DexDisplayState.setOverlays(notificationShade = false, taskSwitcher = false)
                DexDisplayState.markRecentsClosed()
                DexDisplayState.setDesktopVisible(
                    DexWindowControl.isLauncherHome(currentTop(target)),
                )
            }

            /**
             * 关闭通知/快捷设置/媒体面板（launcher 的 Pot 覆盖窗口）。
             *
             * 真机实测：通知面板（m5.O 这类混淆类名的 KEYGUARD_DIALOG）能被 display 级 BACK 关掉；
             * 但任务栏时钟弹出的日历/电池小弹层（同类 Pot 窗口）完全不吃 BACK——显示级 BACK 和
             * input BACK 都无效，只有系统广播 CLOSE_SYSTEM_DIALOGS 能把它收起（实测立即消失）。
             * 所以顺序是：display 级 BACK → CLOSE_SYSTEM_DIALOGS 广播 → input BACK 兜底。
             */
            private suspend fun dismissShade(target: Int): Boolean {
                val viaKey = runCatching {
                    SpikeShell.consoleKey(target, android.view.KeyEvent.KEYCODE_BACK, 0)
                }.getOrDefault("ERR")
                kotlinx.coroutines.delay(240)
                var state = overlayState(target)
                var broadcastExit: Int? = null
                if (state.notificationShade) {
                    broadcastExit = runCatching {
                        ShizukuTools.exec("am broadcast -a android.intent.action.CLOSE_SYSTEM_DIALOGS", 4_000).code
                    }.getOrNull()
                    kotlinx.coroutines.delay(240)
                    state = overlayState(target)
                }
                var fallbackExit: Int? = null
                if (state.notificationShade) {
                    fallbackExit = runCatching {
                        ShizukuTools.exec("input -d $target keyevent KEYCODE_BACK", 4_000).code
                    }.getOrNull()
                    kotlinx.coroutines.delay(240)
                    state = overlayState(target)
                }
                DexDisplayState.setOverlays(state.notificationShade, state.taskSwitcher)
                if (!state.notificationShade) {
                    val top = currentTop(target)
                    DexDisplayState.setDesktopVisible(
                        DexWindowControl.isLauncherHome(top) && !state.taskSwitcher,
                    )
                }
                DexCarRepo.log(
                    "DEX: shade dismiss display=$target via=consoleKey result=$viaKey " +
                        "broadcastExit=$broadcastExit fallbackExit=$fallbackExit " +
                        "closed=${!state.notificationShade} switcher=${state.taskSwitcher}",
                )
                return !state.notificationShade
            }

            private suspend fun launchTaskbarHome(target: Int): Boolean {
                val cmd = "am start -a android.intent.action.MAIN -c android.intent.category.SECONDARY_HOME " +
                    "-n com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher " +
                    "--display $target --user 0"
                return try {
                    val r = ShizukuTools.exec(cmd, 6_000)
                    // am 对 “Activity not started, intent delivered to currently running top-most instance”
                    // 仍返回 exit=0：这只说明拉起了旧任务，并不会把桌面切到最前，不能算成功。
                    val text = (r.out + "\n" + r.err).lowercase()
                    val refused = "activity not started" in text || "delivered to currently running" in text
                    val accepted = r.ok && !refused
                    DexCarRepo.log(
                        "DEX: taskbar nav=home display=$target via=am exit=${r.code} accepted=$accepted " +
                            "out=${r.out.take(160)} err=${r.err.take(160)}",
                    )
                    accepted
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    DexCarRepo.log(
                        "DEX: taskbar nav=home display=$target via=am " +
                            "err=${t.javaClass.simpleName}: ${t.message}",
                    )
                    false
                }
            }

            /**
             * 打开 DexCar 自建最近任务面板。
             *
             * 以 TYPE_PRESENTATION 顶层窗口直接叠加在 DeX 副屏上（与 DexLockTaskbar 同级），
             * 完全不启动 Activity、不依赖 DeX 任务栈顺序，也不做 am/move-to-front/focus 轮询：
             * 之前用 Activity 抢栈顶在全屏/自由窗口应用上持续失败并浪费 3~4.6s shell 时间。
             */
            private suspend fun openCustomRecents(target: Int): Boolean {
                val context = appCtx
                if (context == null) {
                    DexCarRepo.log("DEX: recents overlay open failed display=$target reason=no_context")
                    return false
                }
                val wasDesktop = DexDisplayState.desktopVisible
                val started = SystemClock.uptimeMillis()
                val opened = CarRecentsPanel.open(context, target, wasDesktop, taskbarPx())
                DexCarRepo.log(
                    "DEX: recents panel open display=$target ok=$opened via=presentation " +
                        "wasDesktop=$wasDesktop costMs=${SystemClock.uptimeMillis() - started}",
                )
                return opened
            }

            /**
             * 任务栏点击：必须“零等待”响应。
             *
             * 旧实现每次点击前先跑两次 dumpsys（currentTop + overlayState），实测要 0.5~1.2s，
             * 车机上就是明显的“点了没反应”。现在改为：
             * 1) 用最近一次轮询得到的覆盖状态（DexDisplayState）做判定，不再阻塞查询；
             * 2) 立刻注入点击 / 立刻执行宿主导航；
             * 3) 点击完成后在后台协程里回读一次真实状态并校准（reconcileTaskbar）。
             */
            override fun taskbarTap(target: Int, x: Int, y: Int) {
                if (retired) return
                scope.launch {
                    val nav = dexTaskbarNavAt(x)
                    // 锁屏补位任务栏激活时，图标区由宿主接管并切回对应应用；
                    // 原生任务栏此时已被三星隐藏，绝不能再把点击透传给原生。
                    val lockBarActive = DexLockTaskbar.isActiveFor(target)
                    if (lockBarActive) {
                        DexLockTaskbar.flashTap(target, x)
                        if (nav == null && DexLockTaskbar.isAppsButtonAt(target, x, width)) {
                            val ctx = appCtx
                            if (ctx == null) {
                                DexCarRepo.log("DEX: app_drawer button ignored display=$target no_context")
                                return@launch
                            }
                            DexLockAppDrawer.toggle(ctx, target, width, height, taskbarPx())
                            return@launch
                        }
                        if (DexLockAppDrawer.isOpenFor(target)) {
                            DexLockAppDrawer.closeForDisplay(target, if (nav == null) "taskbar_icon" else "taskbar_nav_${nav.name.lowercase()}")
                            // 锁屏应用抽屉打开时按 BACK 只收抽屉，不再把返回透给后面的应用。
                            if (nav == DexTaskbarNav.BACK) return@launch
                        }
                        if (nav == null) {
                            val item = DexLockTaskbar.itemAt(target, x, width)
                            if (item == null) return@launch
                            if (item.task.taskId <= 0) {
                                // 首帧占位图标（真实 recentTasks 尚未返回）：只触发刷新，不向 -1 发聚焦命令。
                                DexLockTaskbar.requestRefresh()
                                return@launch
                            }
                            val pkg = item.packageName
                            // 锁屏保活期间不直接聚焦任务（WMS 会把全屏任务 relayout 成错位小窗）；
                            // 记录待启动任务，解锁稳定后由 watchDexDesktop 统一恢复。
                            pendingLockLaunch = item.task
                            DexLockTaskbar.setActiveOptimistic(target, pkg)
                            DexLockTaskbar.requestRefresh()
                            DexCarRepo.log(
                                "DEX: lock_taskbar icon display=$target x=$x pkg=$pkg " +
                                    "label=${item.label} deferred=until_unlock taskId=${item.task.taskId}",
                            )
                            return@launch
                        }
                    }
                    val customBefore = CarRecentsPanel.isOpen(target) || CarRecentsOverlay.isOpenFor(target)
                    val switcherBefore = DexDisplayState.taskSwitcherVisible ||
                        DexDisplayState.recentsLikelyOpen
                    val shadeBefore = DexDisplayState.notificationShadeVisible
                    DexCarRepo.log(
                        "DEX-TOUCH-DIAG: taskbarTap display=$target at=$x,$y nav=$nav " +
                            "lockBarActive=$lockBarActive dexOverlayNative=$dexOverlayNative " +
                            "shadeBefore=$shadeBefore customBefore=$customBefore switcherBefore=$switcherBefore",
                    )
                    // 锁屏补位任务栏激活时三键也必须走宿主逻辑（原生任务栏已隐藏，注入只会落空）。
                    if (dexOverlayNative && !lockBarActive) {
                        if (customBefore) {
                            val closed = if (CarRecentsOverlay.isOpenFor(target)) {
                                CarRecentsOverlay.closeAndAwait(target)
                            } else {
                                CarRecentsPanel.closeAndAwait(target)
                            }
                            DexCarRepo.log("DEX: taskbar native custom-recents-close display=$target nav=$nav closed=$closed")
                            scope.launch { reconcileTaskbar(target, "native custom-dismiss nav=$nav") }
                            return@launch
                        }
                        // 原生任务栏：点击直通，不再做任何前置命令。
                        val result = runCatching { SpikeShell.mouseClick(target, x, y) }.getOrDefault("ERR")
                        if (switcherBefore && nav != null) {
                            // 多任务中心开着时点三键：原生只会把覆盖层重新顶开（关不掉），
                            // 注入后立刻走完整的收起流程（APP_SWITCH 开关 → 移除 recents task → 兜底）。
                            val closed = dismissRecents(target)
                            DexCarRepo.log(
                                "DEX: taskbar native recents-close display=$target nav=$nav closed=$closed",
                            )
                        }
                        scope.launch { reconcileTaskbar(target, "native nav=$nav result=$result") }
                        return@launch
                    }
                    // 自建虚拟屏：三键由宿主处理（系统按键会被路由到手机主屏）。
                    when (nav) {
                        DexTaskbarNav.BACK -> {
                            if (customBefore) {
                                val closed = if (CarRecentsOverlay.isOpenFor(target)) {
                                    CarRecentsOverlay.closeAndAwait(target)
                                } else {
                                    CarRecentsPanel.closeAndAwait(target)
                                }
                                DexCarRepo.log(
                                    "DEX: taskbar nav=back display=$target at=$x,$y action=custom-dismiss closed=$closed",
                                )
                                scope.launch { reconcileTaskbar(target, "back-custom-dismiss closed=$closed") }
                                return@launch
                            }
                            // 锁屏补位任务栏激活时原生 Quickstep 任务栏已被隐藏，旧的 switcher 状态
                            // 可能只是锁屏前的残留：不能为它发 APP_SWITCH/移除任务，直接给应用发 BACK。
                            if (switcherBefore && !lockBarActive) {
                                val closed = dismissRecents(target)
                                DexCarRepo.log(
                                    "DEX: taskbar nav=back display=$target at=$x,$y action=dismiss " +
                                        "closed=$closed",
                                )
                                scope.launch { reconcileTaskbar(target, "back-dismiss") }
                                return@launch
                            }
                            if (shadeBefore) {
                                val shadeClosed = dismissShade(target)
                                DexCarRepo.log(
                                    "DEX: taskbar nav=back display=$target shadeBefore=true shadeClosed=$shadeClosed",
                                )
                                if (shadeClosed) {
                                    // 这一次 BACK 已经用来收起面板，不能往下面的应用再发一次返回，
                                    // 否则“关通知面板”会顺带把前台应用退回上一页。
                                    scope.launch { reconcileTaskbar(target, "back-shade") }
                                    return@launch
                                }
                            }
                            // 任务栏返回只发单次 display 级 BACK；不复用中控键的 900ms 双击退出，
                            // 避免用户连续返回两级页面时把前台应用直接 force-stop。
                            val back = try {
                                SpikeShell.consoleKey(target, android.view.KeyEvent.KEYCODE_BACK, 0)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (t: Throwable) {
                                "ERR ${t.javaClass.simpleName}: ${t.message}"
                            }
                            if (back != "OK") {
                                runCatching {
                                    ShizukuTools.exec("input -d $target keyevent KEYCODE_BACK", 4_000)
                                }
                            }
                            DexCarRepo.log("DEX: taskbar nav=back display=$target at=$x,$y input=console result=$back")
                            scope.launch { reconcileTaskbar(target, "back") }
                            return@launch
                        }
                        DexTaskbarNav.HOME -> {
                            // DeX 桌面上点 Home 只会聚焦桌面，已展开的 freeform 窗口仍留在最前。
                            // 与原生 HOME 点击并发执行 helper 最小化，让 Home 真正露出桌面（不阻塞首击）。
                            // 不依赖 desktopVisible 判断：桌面在 freeform 后面时该值可能已为 true，
                            // 若因此跳过最小化会留下“桌面+浮窗”叠加；minimizeVisibleFreeforms 自己会跳过无浮窗场景。
                            if (!lockBarActive) {
                                scope.launch {
                                    val minimized = runCatching { DexWindowControl.minimizeVisibleFreeforms(target) }
                                        .getOrDefault(0)
                                    if (minimized > 0) {
                                        DexLockTaskbar.requestRefresh()
                                        DexCarRepo.log("DEX: taskbar nav=home minimizedFreeforms=$minimized display=$target")
                                    }
                                }
                            }
                            // 自建虚拟屏三键由宿主处理。真机日志里用户点 HOME 的坐标多在 (94..123, 704..706)，
                            // 贴近任务栏下沿会导致原生点击不命中（RECENTS 用固定中心点一直有效）。
                            // 这里统一改点任务栏三键中心 (103, height - taskbarPx/2)，随后按
                            // 原生点击 → display 级 HOME 键 → input HOME → am SecondaryLauncher
                            // → 带 NEW_TASK|RESET_TASK flag 的桌面启动 → 聚焦副屏 Home 任务
                            // 逐级回读校验，避免某一步在 ROM 上只返回成功但不切换前台。
                            var customClosed: Boolean? = null
                            if (customBefore) {
                                customClosed = if (CarRecentsOverlay.isOpenFor(target)) {
                                    CarRecentsOverlay.closeAndAwait(target)
                                } else {
                                    CarRecentsPanel.closeAndAwait(target)
                                }
                                DexDisplayState.setOverlays(false, false)
                                DexDisplayState.markRecentsClosed()
                                DexCarRepo.log(
                                    "DEX: taskbar nav=home display=$target customRecentsClosed=$customClosed",
                                )
                            }
                            val homeY = (height - taskbarPx() / 2).coerceIn(0, (height - 1).coerceAtLeast(0))
                            val homeX = 103.coerceIn(0, (width - 1).coerceAtLeast(0))
                            val tapAt = android.os.SystemClock.uptimeMillis()
                            // 锁屏补位任务栏激活时原生任务栏已被三星隐藏，绝不能先向底栏坐标注入鼠标点击：
                            // 那一击会穿透到正在导航/播放的应用内容上。直接走 display 级 HOME 流程。
                            val click = if (lockBarActive) {
                                "skip_lock_bar"
                            } else {
                                runCatching { SpikeShell.mouseClick(target, homeX, homeY) }.getOrDefault("ERR")
                            }
                            val costMs = android.os.SystemClock.uptimeMillis() - tapAt
                            scope.launch {
                                if (!lockBarActive && (switcherBefore || shadeBefore)) {
                                    kotlinx.coroutines.delay(240)
                                    if (recentsVisible(target)) {
                                        val closed = dismissRecents(target)
                                        DexCarRepo.log(
                                            "DEX: taskbar nav=home display=$target recentsDismissed=$closed",
                                        )
                                    }
                                    if (DexDisplayState.notificationShadeVisible) dismissShade(target)
                                }
                                var top: DexWindowControl.DeckTask? = null
                                var home = false
                                var via = if (lockBarActive) "lock_skip_native" else "native_click"
                                var consoleResult: String? = null
                                var inputExit: Int? = null
                                var launched: Boolean? = null
                                var amFlags: Boolean? = null
                                var homeTaskId: Int = -1
                                var homeFocus: String? = null
                                var removedTop: Int = -1
                                if (!lockBarActive) {
                                    val checked = confirmHome(target, 220L)
                                    top = checked.first
                                    home = checked.second
                                }
                                // 锁屏补位任务栏激活时原生任务栏已被三星隐藏，consoleKey/input HOME
                                // 可能被路由到手机主屏或直接落空。优先直接聚焦副屏 launcher Home 任务。
                                if (!home && lockBarActive) {
                                    homeTaskId = runCatching { DexWindowControl.launcherHomeTaskId(target) }
                                        .getOrDefault(-1)
                                    if (homeTaskId > 0) {
                                        val fr = runCatching {
                                            ShizukuTools.exec("am task focus $homeTaskId", 4_000)
                                        }.getOrNull()
                                        homeFocus = "focus(exit=${fr?.code})"
                                        val checked = confirmHome(target, 120L)
                                        top = checked.first
                                        home = checked.second
                                        via = "focus_home_task"
                                    }
                                }
                                if (!home) {
                                    consoleResult = runCatching {
                                        SpikeShell.consoleKey(target, android.view.KeyEvent.KEYCODE_HOME, 0)
                                    }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }
                                    val checked = confirmHome(target, 150L)
                                    top = checked.first
                                    home = checked.second
                                    via = "console_home"
                                }
                                if (!home) {
                                    inputExit = runCatching {
                                        ShizukuTools.exec("input -d $target keyevent KEYCODE_HOME", 4_000).code
                                    }.getOrNull()
                                    val checked = confirmHome(target, 150L)
                                    top = checked.first
                                    home = checked.second
                                    via = "input_home"
                                }
                                if (!home) {
                                    launched = launchTaskbarHome(target)
                                    val checked = confirmHome(target, 150L)
                                    top = checked.first
                                    home = checked.second
                                    via = "am"
                                }
                                if (!home) {
                                    // 兜底 A：带 NEW_TASK|RESET_TASK_IF_NEEDED 重新拉起副屏桌面，
                                    // 部分 ROM 上不带 flag 只会把 intent 投给现有实例而不切换前台。
                                    val r = runCatching {
                                        ShizukuTools.exec(
                                            "am start --display $target --user 0 -f 0x10200000 " +
                                                "-a android.intent.action.MAIN " +
                                                "-c android.intent.category.SECONDARY_HOME " +
                                                "-n com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher",
                                            5_000,
                                        )
                                    }.getOrNull()
                                    val text = ((r?.out ?: "") + "\n" + (r?.err ?: "")).lowercase()
                                    val refused = "activity not started" in text || "delivered to currently running" in text
                                    amFlags = r?.ok == true && !refused
                                    val checked = confirmHome(target, 150L)
                                    top = checked.first
                                    home = checked.second
                                    via = "am_flags"
                                }
                                if (!home) {
                                    // 兜底 B：直接聚焦副屏 launcher Home 任务（不依赖 HOME 键路由到哪块屏）。
                                    if (homeTaskId <= 0) {
                                        homeTaskId = runCatching { DexWindowControl.launcherHomeTaskId(target) }
                                            .getOrDefault(-1)
                                    }
                                    if (homeTaskId > 0) {
                                        val fr = runCatching {
                                            ShizukuTools.exec("am task focus $homeTaskId", 4_000)
                                        }.getOrNull()
                                        homeFocus = (homeFocus?.plus("/") ?: "") +
                                            "focus(exit=${fr?.code} out=${fr?.out?.trim()?.take(40)})"
                                        val checked = confirmHome(target, 120L)
                                        top = checked.first
                                        home = checked.second
                                        via = "focus_home_task"
                                    }
                                }
                                if (!home) {
                                    // 不再用 `am stack remove <topTask>` 兜底：实测锁屏补位任务栏点 HOME
                                    // 时前面几步已经把桌面切到前台，只是任务栈里旧自由窗口仍标 visible=true
                                    // 导致回读误判；继续跑兜底会把正在导航的百度地图任务直接删掉。
                                    // 现在桌面确认改看窗口 Z 序，正常在 focus 后立即成功；若仍失败只如实记录，
                                    // 宁可这次不切桌面，也不能为了切桌面杀掉用户正在用的应用。
                                    DexCarRepo.log(
                                        "DEX: taskbar nav=home display=$target home=false top=${topLabel(top)} " +
                                            "fx=$homeFocus console=$consoleResult inputExit=$inputExit " +
                                            "fallbackAm=$launched amFlags=$amFlags",
                                    )
                                }
                                // 已回读确认桌面在前：立即把触摸语义切回桌面/鼠标，不再等
                                // reconcileTaskbar 的 200ms 延时 + 又一轮 dumpsys。否则用户点完
                                // 主页马上点桌面图标，第一下仍按应用原生触摸下发会被 Launcher 忽略。
                                if (home) DexDisplayState.setDesktopVisible(true)
                                DexCarRepo.log(
                                    "DEX: taskbar nav=home display=$target at=$homeX,$homeY tap=$x,$y click=$click " +
                                        "costMs=$costMs via=$via home=$home console=$consoleResult " +
                                        "inputExit=$inputExit fallbackAm=$launched amFlags=$amFlags " +
                                        "homeTask=$homeTaskId homeFocus=$homeFocus removedTop=$removedTop " +
                                        "topAfter=${topLabel(top)}",
                                )
                                reconcileTaskbar(target, "home via=$via click=$click costMs=$costMs home=$home")
                            }
                            return@launch
                        }
                        DexTaskbarNav.RECENTS -> {
                            if (CarRecentsOverlay.isOpenFor(target)) {
                                val closed = CarRecentsOverlay.closeAndAwait(target)
                                DexCarRepo.log(
                                    "DEX: taskbar nav=recents display=$target at=$x,$y action=car-recents-dismiss closed=$closed",
                                )
                                scope.launch { reconcileTaskbar(target, "recents-car-dismiss closed=$closed") }
                                return@launch
                            }
                            if (CarRecentsPanel.isOpen(target)) {
                                val closed = CarRecentsPanel.closeAndAwait(target)
                                DexCarRepo.log(
                                    "DEX: taskbar nav=recents display=$target at=$x,$y action=custom-dismiss closed=$closed",
                                )
                                scope.launch { reconcileTaskbar(target, "recents-custom-dismiss closed=$closed") }
                                return@launch
                            }
                            if (switcherBefore && !lockBarActive) {
                                // 兼容旧 Quickstep 多任务页：若它意外还在前台，先走收起兜底链。
                                val clicked = runCatching { SpikeShell.mouseClick(target, x, y) }
                                    .getOrDefault("ERR")
                                scope.launch {
                                    kotlinx.coroutines.delay(260)
                                    var closed = !recentsVisible(target)
                                    if (!closed) closed = dismissRecents(target)
                                    if (closed) markRecentsClosed(target)
                                    DexCarRepo.log(
                                        "DEX: taskbar nav=recents display=$target at=$x,$y " +
                                            "action=dismiss-system click=$clicked closed=$closed",
                                    )
                                    reconcileTaskbar(target, "recents-dismiss-system click=$clicked")
                                }
                                return@launch
                            }
                            var shadeStillOpen = shadeBefore
                            if (shadeBefore) {
                                val shadeClosed = dismissShade(target)
                                shadeStillOpen = !shadeClosed
                                DexCarRepo.log(
                                    "DEX: taskbar nav=recents display=$target shadeBefore=true shadeClosed=$shadeClosed",
                                )
                                kotlinx.coroutines.delay(100)
                            }
                            // 三星原生 RecentsActivity 在 720p 副屏上只画顶栏、无任务卡片（已实测），
                            // 改为自建 GL 位图多任务面板：不建 Window、不走系统 Quickstep，卡片来自
                            // DexWindowControl.recentTasks，点击切前台、关闭按钮移除任务。
                            val ctx = appCtx
                            if (ctx == null) {
                                DexCarRepo.log("DEX: taskbar nav=recents display=$target ignored no_context")
                                return@launch
                            }
                            CarRecentsOverlay.open(ctx, target, width, height, taskbarPx())
                            DexCarRepo.log(
                                "DEX: taskbar nav=recents display=$target at=$x,$y action=open-car-recents " +
                                    "lockBarActive=$lockBarActive shadeStillOpen=$shadeStillOpen",
                            )
                            scope.launch {
                                kotlinx.coroutines.delay(260)
                                reconcileTaskbar(target, "recents-open-car")
                            }
                            return@launch
                        }
                        null -> Unit
                    }
                    if (customBefore) {
                        // 多任务面板打开时点任务栏右侧图标：先收起面板，再把点击透给原生任务栏。
                        val closed = if (CarRecentsOverlay.isOpenFor(target)) {
                            CarRecentsOverlay.closeAndAwait(target)
                        } else {
                            CarRecentsPanel.closeAndAwait(target)
                        }
                        DexDisplayState.setOverlays(false, false)
                        DexDisplayState.markRecentsClosed()
                        DexCarRepo.log(
                            "DEX: taskbar icon dismisses recents overlay display=$target closed=$closed",
                        )
                    }
                    // 图标 / 通知区 / 快捷面板：直接注入鼠标点击，注入后再后台校准状态。
                    val iconAt = android.os.SystemClock.uptimeMillis()
                    val result = runCatching { SpikeShell.mouseClick(target, x, y) }.getOrDefault("ERR")
                    val iconCost = android.os.SystemClock.uptimeMillis() - iconAt
                    if (iconCost > 80L) {
                        // 仅在注入本身超过 80ms 时留痕，方便继续排查底部状态栏“点了没反应”。
                        DexCarRepo.log("DEX: taskbar slow display=$target at=$x,$y costMs=$iconCost result=$result")
                    }
                    scope.launch { reconcileTaskbar(target, "icon result=$result costMs=$iconCost") }
                }
            }

            /**
             * 点击后的后台校准：回读一次真实顶层任务与覆盖窗口，更新桌面/多任务/通知面板状态。
             * 只在协程里跑，不影响点击响应速度；多任务已收起时清掉回退记录。
             */
            private suspend fun reconcileTaskbar(target: Int, reason: String) {
                // 连续点图标时只保留最新一次校准，避免多次 dumpsys 排队把后续点击拖慢。
                reconcileJob?.cancel()
                val job = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                reconcileJob = job
                kotlinx.coroutines.delay(200)
                if (CarRecentsOverlay.isOpenFor(target)) {
                    DexDisplayState.setOverlays(false, false)
                    DexDisplayState.markRecentsClosed()
                    DexCarRepo.log("DEX: taskbar state display=$target $reason topAfter=self/car-recents")
                    return
                }
                if (CarRecentsPanel.isOpen(target)) {
                    val panelOverlay = overlayState(target)
                    DexDisplayState.setOverlays(panelOverlay.notificationShade, false)
                    DexDisplayState.markRecentsClosed()
                    DexDisplayState.setDesktopVisible(false)
                    DexCarRepo.log(
                        "DEX: taskbar state display=$target $reason topAfter=self/recents-panel " +
                            "shade=${panelOverlay.notificationShade} switcher=false",
                    )
                    return
                }
                val top = currentTop(target)
                val overlay = overlayState(target)
                DexDisplayState.setOverlays(overlay.notificationShade, overlay.taskSwitcher)
                val home = DexWindowControl.isLauncherHome(top)
                DexDisplayState.setDesktopVisible(
                    home && !overlay.taskSwitcher && !overlay.notificationShade,
                )
                // 桌面确实在前且多任务中心不可见：把“刚打开过多任务”的开关记账一并清掉，
                // 否则用户下一次点 Recents 会被误判成“要收起”，反而再打开一次。
                if (home && !overlay.taskSwitcher) DexDisplayState.markRecentsClosed()
                DexCarRepo.log(
                    "DEX: taskbar state display=$target $reason topAfter=${topLabel(top)} " +
                        "shade=${overlay.notificationShade} switcher=${overlay.taskSwitcher}",
                )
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

        /** 诊断入口：绕过车载引擎 grant，直接走 handleDexFrame 全链路（任务栏/锁屏栏/抽屉/标题栏）。 */
        fun debugDispatch(action: Int, x: Int, y: Int): Boolean {
            if (retired) return false
            val cx = x.coerceIn(0, (width - 1).coerceAtLeast(0))
            val cy = y.coerceIn(0, (height - 1).coerceAtLeast(0))
            val frame = CarTouchFrame.fromNative(action, intArrayOf(0, cx, cy)) ?: return false
            main.post {
                if (retired) return@post
                if (frame.masked == MotionEvent.ACTION_DOWN) noteUserInteraction()
                if (SettingsStore.dexMode) {
                    handleDexFrame(frame, engineToken, 0L) { true }
                } else {
                    val page = MapController.touchPageStamp()
                    val grant = CarTouchGesture.Grant(engineToken, 0L, page)
                    gesture.dispatch(frame, grant, true) {
                        targetForDown(page, { true }) { CarReceiverUi.state.value.screenOwned != false }
                    }
                }
            }
            return true
        }

        override fun onTouchFrame(engineGeneration: Long, screenGrant: Long, canvasWidth: Int, canvasHeight: Int,
                                  action: Int, pointers: IntArray) {
            if (retired || engineGeneration != engineToken) return
            val frame = CarTouchFrame.fromNative(action, pointers) ?: return
            if (frame.masked != MotionEvent.ACTION_CANCEL && (canvasWidth != width || canvasHeight != height)) return
            if (frame.masked != MotionEvent.ACTION_CANCEL) noteUserInteraction()
            val page = MapController.touchPageStamp()
            val grant = CarTouchGesture.Grant(engineGeneration, screenGrant, page)
            fun grantCurrent() = !retired && RustCoreBridge.nativeTouchGrantCurrent(engineGeneration, screenGrant)
            main.post {
                if (retired) return@post
                if (SettingsStore.dexMode) {
                    handleDexFrame(frame, engineGeneration, screenGrant, ::grantCurrent)
                    return@post
                }
                gesture.dispatch(frame, grant, grantCurrent() && MapController.touchPageStamp() == page) {
                    targetForDown(page, ::grantCurrent) { CarReceiverUi.state.value.screenOwned != false }
                }
            }
        }

        private var lastTouchDropLogAt = 0L
        private var appDrawerGesture = false
        private var recentsGesture = false
        private var lastDrawerGuardLogAt = 0L
        private var lastRecentsGuardLogAt = 0L

        private fun handleDexFrame(
            frame: CarTouchFrame,
            engineGeneration: Long,
            screenGrant: Long,
            current: () -> Boolean,
        ) {
            val target = displayId
            val grantOk = target > 0 && running && current()
            if (!grantOk) {
                val nowMs = SystemClock.uptimeMillis()
                if (nowMs - lastTouchDropLogAt >= 1_000L) {
                    lastTouchDropLogAt = nowMs
                    val reason = when {
                        target <= 0 -> "target_invalid"
                        !running -> "not_running"
                        retired -> "retired"
                        else -> "grant_not_current"
                    }
                    DexCarRepo.log(
                        "DEX-TOUCH-DROP: reason=$reason target=$target running=$running " +
                            "retired=$retired gen=$engineGeneration grant=$screenGrant " +
                            "action=${frame.masked} at=${frame.x},${frame.y}",
                    )
                }
                return
            }
            if (frame.masked == MotionEvent.ACTION_DOWN) {
                dexDisplay = target
                lastDexTouchAt = SystemClock.uptimeMillis()
            }
            val inBarY = inTaskbar(frame.y)
            // 来电浮窗画在合成器最上层，点击必须先由它消费，不能再落到后面的应用/标题栏。
            if (DexCallOverlay.onTouch(frame) { current() }) return
            // 锁屏应用抽屉刚关闭的 320ms 内吞掉触摸，防止关闭手势/关闭按钮后的下一帧落到桌面误开应用。
            if (DexLockAppDrawer.shouldSwallowTouch()) {
                val nowMs = SystemClock.uptimeMillis()
                if (nowMs - lastDrawerGuardLogAt >= 1_000L) {
                    lastDrawerGuardLogAt = nowMs
                    DexCarRepo.log("DEX: app_drawer touch_guard swallowed action=${frame.masked} at=${frame.x},${frame.y}")
                }
                return
            }
            // 自建多任务面板刚关闭的 320ms 内吞掉触摸，避免关面板/切任务的点击透传到下层。
            if (CarRecentsOverlay.shouldSwallowTouch()) {
                val nowMs = SystemClock.uptimeMillis()
                if (nowMs - lastRecentsGuardLogAt >= 1_000L) {
                    lastRecentsGuardLogAt = nowMs
                    DexCarRepo.log("DEX: car_recents touch_guard swallowed action=${frame.masked} at=${frame.x},${frame.y}")
                }
                return
            }
            // 自建多任务面板打开时：内容区触摸全部由面板消费；底部任务栏仍走原任务栏点击分发。
            if (CarRecentsOverlay.isOpenFor(target)) {
                if (frame.masked == MotionEvent.ACTION_DOWN) {
                    if (!inBarY) {
                        recentsGesture = true
                        CarRecentsOverlay.onFrame(frame)
                        return
                    }
                    recentsGesture = false
                    CarRecentsOverlay.cancelGesture()
                } else if (recentsGesture) {
                    CarRecentsOverlay.onFrame(frame)
                    if (frame.masked == MotionEvent.ACTION_UP || frame.masked == MotionEvent.ACTION_CANCEL) {
                        recentsGesture = false
                    }
                    return
                }
            }
            // 锁屏应用抽屉打开时：内容区触摸全部由抽屉消费；底部任务栏仍走原任务栏点击分发。
            if (DexLockAppDrawer.isOpenFor(target)) {
                if (frame.masked == MotionEvent.ACTION_DOWN) {
                    if (!inBarY) {
                        appDrawerGesture = true
                        DexLockAppDrawer.onFrame(frame)
                        return
                    }
                    appDrawerGesture = false
                    DexLockAppDrawer.cancelGesture()
                } else if (appDrawerGesture) {
                    DexLockAppDrawer.onFrame(frame)
                    if (frame.masked == MotionEvent.ACTION_UP || frame.masked == MotionEvent.ACTION_CANCEL) {
                        appDrawerGesture = false
                    }
                    return
                }
            }
            // 自由窗口自绘标题栏：拖动/全屏按钮手势全部由它消费，不再透给应用。
            if (DexWindowChrome.onTouch(frame)) return
            val lockBarActive = DexLockTaskbar.isActiveFor(target)
            val navAt = dexTaskbarNavAt(frame.x)
            val shadeVisible = DexDisplayState.notificationShadeVisible
            // 通知/媒体面板打开时，底栏右侧是面板内容（媒体控件等），必须原样下发原生触摸；
            // 之前这里仍把它当 DeX 桌面转成 mouseClick，媒体暂停键被鼠标注入误触成下一首。
            val shadeBottomContent = shadeVisible && inBarY && navAt == null && !lockBarActive
            val event = DexTouchStateMachine.Event(
                action = frame.masked,
                pointerCount = frame.pointerCount,
                x = frame.x,
                y = frame.y,
                time = SystemClock.uptimeMillis(),
                // OVERLAY 原生 DeX 上，通知面板（Pot）与 Task Switcher 都是 launcher 的系统窗口，
                // 与桌面一样只可靠响应鼠标：单击翻译成 mouseClick（坐标与桌面完全一致），
                // 拖动仍由状态机在超过阈值后补发原生 DOWN 继续走触摸。
                // 例外：通知面板底栏媒体区是面板内容，必须走原生触摸，不能转鼠标点击。
                desktopVisible = !CarRecentsPanel.isOpen(target) &&
                    !CarRecentsOverlay.isOpenFor(target) && !shadeBottomContent &&
                    (DexDisplayState.desktopVisible ||
                        (dexOverlayNative && (DexDisplayState.taskSwitcherVisible ||
                            shadeVisible))),
                // 通知/媒体面板打开时，底部非导航区域属于面板内容（媒体控件等），必须走原生触摸；
                // 左下角 BACK/HOME/RECENTS 三键仍由宿主接管，保证面板打开时也能返回/回桌面/切多任务。
                // 锁屏补位任务栏激活时整条底栏都归补位栏（含图标区），即使状态残留为“面板打开”
                // 或原生任务栏已被三星隐藏，也必须走宿主分发，不能把图标点击透传到栏后应用。
                inTaskbar = shouldRouteBottomBar(
                    inBarY = inBarY,
                    lockTaskbarActive = lockBarActive,
                    dexOverlayNative = dexOverlayNative,
                    shadeVisible = shadeVisible,
                    navColumn = navAt != null,
                ),
                overlayContains = false,
            )
            if (frame.masked == MotionEvent.ACTION_DOWN && inBarY) {
                val branch = when {
                    event.inTaskbar -> "TaskbarTap"
                    event.desktopVisible -> "DesktopMouse"
                    else -> "NativeTouch"
                }
                DexCarRepo.log(
                    "DEX-TOUCH-DIAG: down target=$target at=${frame.x},${frame.y} " +
                        "inBarY=$inBarY navAt=$navAt shadeVisible=$shadeVisible " +
                        "shadeBottomContent=$shadeBottomContent lockBarActive=$lockBarActive " +
                        "desktopVisible=${event.desktopVisible} branch=$branch",
                )
            }
            dexTouch.onFrame(target, event, frame)
        }

        fun retire() {
            // 退役标记与主线程的「右键最终校验 + 注入」共用同一把生命周期锁（dexTouch.markRetired）。
            dexTouch.markRetired {
                retired = true
                SpikeShell.cancelPendingTouches()
                main.removeCallbacks(dexLongPress)
                main.post { dexTouch.reset() }
                main.post { gesture.cancel() }
            }
        }

        fun cancelRetiredGesture() {
            if (Looper.myLooper() == Looper.getMainLooper()) gesture.cancelIfRetired()
            else main.post { gesture.cancelIfRetired() }
        }

        fun cancelGesture() = gesture.cancel()

        private fun targetForDown(
            page: CarTouchPage.Stamp, grantCurrent: () -> Boolean, screenAllowed: () -> Boolean,
        ): CarTouchGesture.Target? {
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
            if (!screenAllowed()) return null
            fun samePage() = MapController.touchPageStamp() == page
            if (page.map) {
                if (!MapController.fullscreenInputActive) return null
                val mapDisplay = MapController.fullscreenDisplayId.takeIf { it > 0 } ?: return null
                fun sameMap() = samePage() && MapController.fullscreenInputActive &&
                    mapDisplay == MapController.fullscreenDisplayId
                return CarTouchGesture.Target(
                    isCurrent = { sameMap() && screenAllowed() },
                    send = { MapController.onTouch(it, page, grantCurrent) },
                    cancel = { frame ->
                        if (sameMap()) MapController.onTouch(frame, page, grantCurrent)
                        else MapController.cancelRetiredFullscreenTouch()
                    },
                )
            }
            val home = CarHomeWindow.current?.takeIf { it.displayId == displayId && it.root.isAttachedToWindow } ?: return null
            return CarTouchGesture.Target(
                isCurrent = {
                    home === CarHomeWindow.current && samePage() && home.root.isAttachedToWindow &&
                        home.displayId == displayId && screenAllowed()
                },
                send = home::dispatchCarTouch,
            )
        }
    }

    internal fun dispatchYadeaTouch(action: Int, x: Int, y: Int, sessionCurrent: () -> Boolean): Boolean {
        val sink = independentFrameSink ?: return false
        val frame = CarTouchFrame.fromNative(action, intArrayOf(0, x, y)) ?: return false
        val ticket = lifecycle.ticket()
        val page = MapController.touchPageStamp()
        val grant = CarTouchGesture.Grant(ticket, 0, page)
        fun current() = independentFrameSink === sink && lifecycle.isCurrent(ticket) &&
            !MapController.switchingVideoSource && sessionCurrent()
        fun dispatch() {
            yadeaTouchGesture.dispatch(frame, grant, current() && MapController.touchPageStamp() == page) {
                targetForDown(page, ::current, ::current)
            }
        }
        if (Looper.myLooper() == Looper.getMainLooper()) dispatch() else main.post(::dispatch)
        return true
    }

    private fun targetForDown(
        page: CarTouchPage.Stamp, grantCurrent: () -> Boolean, screenAllowed: () -> Boolean,
    ): CarTouchGesture.Target? {
        if (!screenAllowed()) return null
        fun samePage() = MapController.touchPageStamp() == page
        if (page.map) {
            if (!MapController.fullscreenInputActive) return null
            val mapDisplay = MapController.fullscreenDisplayId.takeIf { it > 0 } ?: return null
            fun sameMap() = samePage() && MapController.fullscreenInputActive &&
                mapDisplay == MapController.fullscreenDisplayId
            return CarTouchGesture.Target(
                isCurrent = { sameMap() && screenAllowed() },
                send = { MapController.onTouch(it, page, grantCurrent) },
                cancel = { frame ->
                    if (sameMap()) MapController.onTouch(frame, page, grantCurrent)
                    else MapController.cancelRetiredFullscreenTouch()
                },
            )
        }
        val home = CarHomeWindow.current?.takeIf { it.displayId == displayId && it.root.isAttachedToWindow } ?: return null
        return CarTouchGesture.Target(
            isCurrent = {
                home === CarHomeWindow.current && samePage() && home.root.isAttachedToWindow &&
                    home.displayId == displayId && screenAllowed()
            },
            send = home::dispatchCarTouch,
        )
    }

    /** Retire the page stamp immediately, then cancel a retired gesture on the UI thread. */
    internal fun cancelHomeLayoutTouches() {
        if (!MapController.invalidateHomeLayoutTouch()) return
        cancelRetiredHomeTouches()
    }

    internal fun cancelRetiredHomeTouches() {
        touchListener?.cancelRetiredGesture()
        if (isYadeaSource) {
            if (Looper.myLooper() == Looper.getMainLooper()) yadeaTouchGesture.cancelIfRetired()
            else main.post { yadeaTouchGesture.cancelIfRetired() }
        }
        MapPreview.cancelRetiredCardGesture()
    }

    /** ISS-05 诊断：记录锁屏/解锁前后各屏 topResumedActivity 与摘要。 */
    private suspend fun logLockActivitySnapshot(stage: String, displayId: Int) {
        if (!ShizukuTools.isReady) return
        val out = runCatching {
            ShizukuTools.exec(
                "timeout 2 dumpsys activity activities | grep -E '^Display #|topResumedActivity=|mResumedActivity:'",
                2_500,
            ).out
        }.getOrNull().orEmpty()
        val summary = out.lineSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString(" | ")
            .take(400)
        DexCarRepo.log("CARUI-LOCK-DIAG: stage=$stage display=$displayId activities=[$summary]")
    }

    /** 恢复被投屏会话切断供电的物理主屏；失败时保留状态，交给 monitor finally/服务退出兜底重试。 */
    private fun restorePhysicalPanel(reason: String): Boolean {
        if (physicalPanelPolicy.requestRestoreOnStop() != PhysicalPanelPolicy.Action.POWER_ON) return true
        val ok = SpikeShell.setPhysicalScreenPower(true)
        physicalPanelPolicy.onRestoreResult(ok)
        DexCarRepo.log("CARUI: physical_panel on reason=$reason ok=$ok state=${physicalPanelPolicy.state}")
        return ok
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

    private suspend fun stopLocked(
        keepAudio: Boolean = false,
        idleDisplay: MapPreview.ProjectionDisplay? = null,
        preserveAudioRecovery: Boolean = false,
        preserveDesktop: Boolean = false,
    ) {
        if (!keepAudio) release("audio") { CarAudioCapture.stop(resetRecovery = !preserveAudioRecovery) }
        // 会话在“主屏被收回、出帧已暂停”的状态结束时，下一次连接必须从正常出帧开始。
        DexFramePump.setPaused(false)
        CarRecentsPanel.closeCurrent("session_stop")
        CarRecentsOverlay.closeAll("session_stop")
        DexLockAppDrawer.closeAll("session_stop")
        DexWindowChrome.reset("session_stop")
        DexLockTaskbar.hide()
        if (!preserveDesktop) restorePhysicalPanel("stop")
        if (!running && displayId < 0 && caster == null && !dexActive) return
        if (dexActive && !preserveDesktop) {
            runCatching { DexScreen.exit() }
                .onFailure { DexCarRepo.log("DEX: 恢复屏幕亮度失败 ${it.message}") }
            runCatching { DexDisplay.restore() }
                .onFailure { DexCarRepo.log("DEX: 恢复系统设置失败 ${it.message}") }
            dexActive = false
        }
        dexOverlayNative = false
        // Await surface detachment before destroying encoders; keep the map/navigation alive.
        release("map") { MapController.stop() }
        if (touchListener != null) release("touch") {
            touchListener?.retire()
            touchListener = null
            RustCoreBridge.setTouchListener(null)
        }
        privateHome?.let { home -> release("private home") { withContext(NonCancellable + Dispatchers.Main.immediate) { home.close() } } }
        privateHome = null
        if (shellHomeDisplayId > 0) release("display") { SpikeShell.releaseDisplay(shellHomeDisplayId) }
        shellHomeDisplayId = -1
        DexCallOverlay.stop()
        val wallpaperComp = dexWallpaper
        dexWallpaper = null
        if (wallpaperComp != null) release("wallpaper") { wallpaperComp.release() }
        if (idleDisplay != null && displayService != null && displayService == SpikeShell.userServiceBinder)
            release("parked displays") {
                MapPreview.parkAfterProjection(idleDisplay) { lifecycle.isCurrent(idleDisplay.ticket + 1) }
            }
        displayId = -1
        dexTaskbarHeight = 0
        DexDisplayState.setOverlays(notificationShade = false, taskSwitcher = false)
        // 会话结束必须清掉“多任务中心已打开”的 60s 记账并复位桌面状态：
        // 否则停会话时多任务中心还开着，下一会话第一次点 Recents 会被误判成“收起”。
        DexDisplayState.markRecentsClosed()
        DexDisplayState.setDesktopVisible(true)
        displayService = null
        release("encoder") { caster?.stop() }
        caster = null
        running = false
        videoEncoding = null
        streamFpsPolicy = null
        fpsDynamicUnsupported = false
        fpsIdleDisabled = false
        fpsAppliedLowPower = false
        fpsLastTarget = 0
        fpsLastVerifyUpdateAt = 0L
        fpsLastVerifyTarget = 0
        streamBitrate = 0
        streamInitialBitrate = 0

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
