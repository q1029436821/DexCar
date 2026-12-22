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
    private const val LOW_POWER_STREAM_FPS = StreamThermalPolicy.DEX_LOW_POWER_MAX_FPS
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
    @Volatile private var privateHome: CarHomePresentation? = null
    private var privateFallbackTicket = -1L
    @Volatile private var displayService: IBinder? = null
    private var cpuLock: PowerManager.WakeLock? = null
    @Volatile private var dexWallpaper: DexWallpaperCompositor? = null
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
    @Volatile private var appliedThermalLevel = 0
    @Volatile private var appliedThermalTuning: ThermalStreamTuning = StreamThermalPolicy.NORMAL
    @Volatile private var streamFpsPolicy: AdaptiveRefreshPolicy? = null
    @Volatile private var fpsDynamicUnsupported = false
    @Volatile private var fpsIdleDisabled = false
    @Volatile private var fpsAppliedLowPower = false
    @Volatile private var fpsLastTarget = 0
    @Volatile private var fpsLastVerifyUpdateAt = 0L
    @Volatile private var fpsLastVerifyTarget = 0
    /** 当前编码器会话启动时的码率（用于热档回落后的非重建恢复）。 */
    @Volatile private var streamInitialBitrate = 0
    /** 当前编码器会话的目标码率（ABR/热档运行期调整时同步更新；新会话/重建重置）。 */
    @Volatile private var streamBitrate = 0
    /** 当前热档码率上限（只记录本会话已应用的热档目标，避免覆盖 ABR 的进一步下调）。 */
    @Volatile private var thermalBitrateTarget = 0
    /** 已提示过“当前 plan.fps 受创建时热档限制”的会话计划，避免同一次会话重复刷日志。 */
    @Volatile private var thermalPlanLimitLogged = -1
    @Volatile private var monitorWake: (() -> Unit)? = null
    private var wakeRenewJob: kotlinx.coroutines.Job? = null
    private val wakeLockGuard = Any()
    @Volatile private var appCtx: Context? = null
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
    private data class HomeWindow(val displayId: Int, val screenCycle: Long, val keyguard: Boolean)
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
        val thermalListener = PowerManager.OnThermalStatusChangedListener {
            events.trySend("thermal" to SystemClock.elapsedRealtime())
        }
        val thermalObserved = runCatching {
            power?.addThermalStatusListener(app.mainExecutor, thermalListener)
        }.isSuccess
        var event: Pair<String, Long>? = "monitor_start" to SystemClock.elapsedRealtime()
        var previous = ""
        var previousThermalStatus = -1
        var previousThermalProfile = ""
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
                    val home = ProjectedActivityDiagnostics.visibleWindow(windows.out, sample.displayId)
                    homeWindow.set(HomeWindow(sample.displayId, sample.screenCycle, home?.isKeyguard == true))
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
        var lockProbeUntil = 0L
        var previousKeyguard = false
        val thermalRecovery = ThermalRecoveryPolicy()
        val abrPolicy = VideoBitrateAdaptationPolicy(
            // 720p30 低于 3.5Mbps 时 H.264 文字/导航细节明显发糊；1080p 提高到 5Mbps 下限。
            // 冷启动前几秒 DeX 桌面仍在加载，帧数少且 ACK 统计滞后，连续 3 个低窗口才降档，
            // 链路恢复健康后再逐步回升到热控上限，避免一次瞬时抖动把整段会话锁死在低码率。
            consecutiveLow = 3,
            warmupMs = 8_000L,
            recoveryStableMs = 7_500L,
            recoveryStepFactor = 1.35,
            recoveryHeadroom = 0.70,
            minBitrate = if (plan.width.toLong() * plan.height <= 1280L * 720L) 3_500_000 else 5_000_000,
        )
        var abrCaster: SpikeCaster? = null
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
                // 锁屏时三星会隐藏原生 DeX 底部任务栏：用 DexCar 自己的底部任务栏补齐
                // 三键导航与运行应用图标。顶部只读状态栏已按用户要求移除，不再显示；
                // 任务栏可见性与解锁状态独立计算：熄屏/锁屏/设备锁定立即显示，解锁稳定后才收起。
                val lockTaskbarWant = DexLockTaskbarPolicy.nextVisible(
                    currentlyVisible = lockTaskbarVisible,
                    projectionActive = running && id > 0,
                    displayId = id,
                    keyguardShowing = keyguardShowing,
                    deviceLocked = keyguard?.isDeviceLocked == true,
                    interactive = interactive,
                    settledUnlocked = settledUnlocked,
                )
                if (lockTaskbarWant != lockTaskbarVisible) {
                    lockTaskbarVisible = lockTaskbarWant
                    log("event=lock_taskbar visible=$lockTaskbarWant displayId=$id " +
                        "interactive=$interactive keyguard=$keyguardShowing " +
                        "locked=${keyguard?.isDeviceLocked} settledUnlocked=$settledUnlocked")
                    DexLockTaskbar.requestRefresh()
                }
                DexLockTaskbar.sync(
                    app, id, lockTaskbarVisible,
                    dexTaskbarHeight.takeIf { it > 0 } ?: 56,
                )
                if (DexScreenPolicy.shouldRestoreForUse(
                        interactive, keyguardShowing, keyguard?.isDeviceLocked, DexScreen.isHidden,
                        settled = settledUnlocked,
                    ) && restoreNow >= nextBrightnessRestoreAt) {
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
                if (ShizukuTools.isReady &&
                    lockKeepAlive.shouldWake(now, MapController.screenCycle, screenOffEvent, running, mainAlive,
                        interactive, homeDisplayAwakeForWake)) {
                    val cycle = MapController.screenCycle
                    // 只有系统休眠原因明确是“电源键”才允许重新显示锁屏；自动息屏/超时/Doze
                    // 仍保持黑屏隐藏并静默 WAKEUP，不能因为车机触摸重置了息屏计时器就把手机点亮。
                    val powerKeySleep = if (DexScreen.isHidden && keyguardShowing && !wakeGraceNow &&
                        interactive == false) {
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
                    val ready = when (prepare) {
                        DexScreenPolicy.BeforeWake.HIDE_FOR_LOCK -> DexScreen.hideForLock()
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
                if (DexScreen.isHidden && reapplyNow >= nextHiddenReapplyAt && reapplyNow <= hiddenReapplyUntil) {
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
                if (mainAlive && id > 0 && (changed || probeMap)) {
                    previousActivityState = activityKey
                    val quickly = MapController.mapLockState.value != MapController.LockState.RETRY &&
                        (!keyguardShowing || uptime <= lockProbeUntil)
                    nextMapWindowProbe = uptime + if (quickly) 1_500 else 5_000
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
                val thermalStatus = power?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
                val guard = BatteryThermalState.read(app)
                val thermalTuning = StreamThermalPolicy.tuningFor(thermalStatus, guard)
                if (thermalStatus != previousThermalStatus || thermalTuning.label != previousThermalProfile) {
                    log("event=thermal status=$thermalStatus profile=${thermalTuning.label} " +
                        "charging=${guard.charging} batteryTempC=${guard.batteryTempC} " +
                        "appliedLevel=$appliedThermalLevel fpsCap=${thermalTuning.fpsCap ?: "none"}")
                    previousThermalStatus = thermalStatus
                    previousThermalProfile = thermalTuning.label
                }
                val thermalLevelIncreased = thermalTuning.level > appliedThermalLevel ||
                    (thermalTuning.level == appliedThermalLevel && thermalTuning != appliedThermalTuning)
                val lowPower = dexActive && running && SettingsStore.lowPowerVideo
                val lowPowerChanged = dexActive && running && lowPower != fpsAppliedLowPower
                if (dexActive && running && id > 0 && recovery == null && !MapController.switchingVideoSource) {
                    val c = caster
                    val policy = streamFpsPolicy
                    if (c != null && policy != null) {
                        if (thermalLevelIncreased) {
                            if (thermalTuning.level > appliedThermalLevel) {
                                log("CARUI-FPS: thermal_raised applied=$appliedThermalLevel->${thermalTuning.level} " +
                                    "status=$thermalStatus profile=${thermalTuning.label} charging=${guard.charging} " +
                                    "batteryTempC=${guard.batteryTempC}")
                            }
                            appliedThermalLevel = thermalTuning.level
                            appliedThermalTuning = thermalTuning
                        }
                        val cooledLevel = thermalRecovery.observe(
                            now, appliedThermalLevel, thermalStatus, currentLevel = thermalTuning.level,
                        )
                        if (cooledLevel != null && cooledLevel < appliedThermalLevel) {
                            val previousLevel = appliedThermalLevel
                            appliedThermalLevel = cooledLevel
                            appliedThermalTuning = thermalTuning
                            log("CARUI-FPS: thermal_cooled applied=$previousLevel->$cooledLevel " +
                                "status=$thermalStatus profile=${thermalTuning.label} charging=${guard.charging} " +
                                "batteryTempC=${guard.batteryTempC}")
                        }
                        if (lowPowerChanged) fpsAppliedLowPower = lowPower
                        val effectiveThermal = if (appliedThermalTuning.level == appliedThermalLevel) {
                            appliedThermalTuning
                        } else StreamThermalPolicy.tuningFor(appliedThermalLevel)
                        // 车机收回主屏资源时 Rust 已不写视频帧；编码器同步降档，避免不可见 DeX 持续满载。
                        val screenOwned = CarReceiverUi.state.value.screenOwned
                        if (screenOwned == true) screenGrantSeen = true
                        val screenReleased = screenOwned == false && screenGrantSeen
                        val screenNeverGranted = screenOwned == false && !screenGrantSeen &&
                            now - monitorStartedAt >= SCREEN_RELEASE_GRACE_MS
                        val screenHidden = screenReleased || screenNeverGranted
                        if (screenHidden != resourceHiddenApplied) {
                            resourceHiddenApplied = screenHidden
                            log("CARUI-RESOURCE: screenOwned=${screenOwned != false} screenHidden=$screenHidden " +
                                "encoderCap=${if (screenHidden) CarPlayVideoPolicy.SCREEN_RELEASED_FPS else plan.fps}")
                        }
                        val baseCap = minOf(plan.fps, effectiveThermal.fpsCap ?: plan.fps,
                            if (fpsAppliedLowPower) LOW_POWER_STREAM_FPS else plan.fps).coerceIn(1, 120)
                        val activeCap = CarPlayVideoPolicy.encoderFpsCap(baseCap, screenOwned)
                        val previousCap = policy.maxFps
                        if (activeCap != previousCap) {
                            policy.updateMaxFps(SystemClock.uptimeMillis(), activeCap)
                            log("CARUI-FPS: active_cap=$activeCap previous=$previousCap thermal=$thermalStatus " +
                                "profile=${effectiveThermal.label} lowPower=${fpsAppliedLowPower} plan=${plan.fps} " +
                                "screenHidden=$screenHidden")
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
                                    "thermal=$thermalStatus lowPower=${fpsAppliedLowPower}")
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
                                    // 编码器/虚拟屏刷新在热档下可能不接受更低 target；接受实际帧率并继续推流。
                                    // 重建虚拟屏会移除 DeX 任务、闪屏并中断音频，代价远大于多出的几帧。
                                    if (fpsCapWarnedTarget != activeCap) {
                                        fpsCapWarnedTarget = activeCap
                                        log("CARUI-FPS: cap not enforced requested=$requested " +
                                            "actual=${"%.1f".format(actual)}; keep stream without rebuild")
                                    }
                                }
                            }
                        }
                        // 热档只做非破坏性的码率下调；回落时只在 ABR 没有进一步下调的情况下恢复。
                        val thermalTarget = ((dexBaseBitrate(plan) * effectiveThermal.bitrateScale).toLong())
                            .coerceAtLeast(1_500_000L).toInt()
                        if (thermalTarget != thermalBitrateTarget) {
                            val previous = thermalBitrateTarget
                            thermalBitrateTarget = thermalTarget
                            val targetBitrate = when {
                                thermalTarget < previous -> thermalTarget
                                streamBitrate == previous -> minOf(thermalTarget, streamInitialBitrate)
                                else -> streamBitrate
                            }
                            if (targetBitrate != streamBitrate) {
                                val oldBitrate = streamBitrate
                                val ok = c.updateBitrate(targetBitrate)
                                if (ok) {
                                    streamBitrate = targetBitrate
                                    log("CARUI-FPS: thermal bitrate=${oldBitrate / 1000}->${targetBitrate / 1000}kbps " +
                                        "profile=${effectiveThermal.label} charging=${guard.charging} " +
                                        "batteryTempC=${guard.batteryTempC}")
                                } else {
                                    log("CARUI-FPS: thermal bitrate update rejected target=${targetBitrate / 1000}kbps; " +
                                        "keep ${oldBitrate / 1000}kbps")
                                }
                            }
                        }
                        // 如果会话是在低帧率热档/低功耗下建的屏，plan.fps 和虚拟屏 refresh 已固定；
                        // 恢复时不再重建虚拟屏（会丢失正在运行的地图/音乐），下次连接自动恢复到高帧率。
                        if (!fpsAppliedLowPower) {
                            val desired = StreamThermalPolicy.dexActiveFps(
                                SettingsStore.dexRefresh,
                                SettingsStore.receiverMaxFps,
                                lowPower = false,
                                thermalStatus = if (effectiveThermal.level <= 4) thermalStatus else 4,
                                guard = guard,
                            )
                            if (desired > plan.fps && thermalPlanLimitLogged != plan.fps) {
                                thermalPlanLimitLogged = plan.fps
                                log("CARUI-FPS: recovery_plan_limited desired=$desired plan=${plan.fps} " +
                                    "thermal=$thermalStatus applied=$appliedThermalLevel; keep display without rebuild")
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
                        }
                        if (!abrPolicy.unsupported && streamBitrate > 0) {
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
                                    maxBitrate = minOf(
                                        streamInitialBitrate,
                                        thermalBitrateTarget.takeIf { it > 0 } ?: streamInitialBitrate,
                                    ),
                                )
                            } else null
                            if (target != null && target != streamBitrate) {
                                val previous = streamBitrate
                                val ok = c.updateBitrate(target)
                                if (ok) {
                                    streamBitrate = target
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
            if (monitorWake === wakeMonitor) monitorWake = null
            activityDiagnostics.cancel()
            activitySamples.close()
            recovery?.cancel()
            if (registered) app.unregisterReceiver(receiver)
            if (thermalObserved) runCatching { power?.removeThermalStatusListener(thermalListener) }
        }
    }

    /**
     * 桌面状态守护：从任务栏点应用、或按返回回到桌面时同步“桌面是否在前”。
     * 壁纸合成器只有在桌面真正位于最前时才把 DeX 的纯黑背景 key 成透明；
     * 应用在前台必须是 key=0，否则网易云等黑底播放页会把壁纸透出来。
     */
    private fun shortActivity(activity: String?): String? {
        if (activity.isNullOrBlank()) return null
        val component = activity.substringAfter('/').substringBefore(' ').trim()
        return component.substringAfterLast('.').ifEmpty { component.take(40) }
    }

    private suspend fun watchDexDesktop(context: Context, id: Int) {
        var lastStateKey: String? = null
        var geo: Triple<Int, Int, Int>? = null
        val fittedAt = HashMap<Int, Long>()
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
        var lastWallpaperSig = DexWallpaperCompositor.wallpaperSignature(context)
        // 从手机主屏迁到副屏的旧任务会保留 600dpi 布局（微信只剩标题栏+底栏），
        // 检测到密度失配后冷启动重建；按包记录次数与时间，避免反复重启。
        val staleDensityAttempts = HashMap<String, Int>()
        val staleDensityFixedAt = HashMap<String, Long>()
        var displayDpi: Int? = null
        var nextWallpaperCheck = 0L
        var nextOverlayCheck = 0L
        var nextTaskCheck = 0L
        var lastTouchSeen = 0L
        var overlay = ProjectedActivityDiagnostics.OverlayState()
        while (running && displayId == id) {
            val now = android.os.SystemClock.uptimeMillis()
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
            val recentlyTouched = now - lastDexTouchAt < 4_000L
            // 空闲时不再 1.5s 跑一次过滤 dumpsys（实测单次 300~700ms）：导航/听歌时 4s 一次足够
            // 发现应用切换/桌面状态，触摸后仍保持 350ms 快速跟随，显著降低常驻 CPU 与发热。
            nextTaskCheck = now + if (recentlyTouched) 350L else 4_000L
            if (now >= nextWallpaperCheck) {
                nextWallpaperCheck = now + 1500L
                val sig = DexWallpaperCompositor.wallpaperSignature(context)
                if (sig != lastWallpaperSig) {
                    lastWallpaperSig = sig
                    val updated = DexWallpaperCompositor.loadWallpaper(context)
                    if (updated != null) {
                        dexWallpaper?.setWallpaper(updated)
                        DexCarRepo.log("DEX: 壁纸已刷新 signature=$sig")
                    }
                }
            }
            val fastTask = runCatching { DexWindowControl.topTaskFast(id) }.getOrNull()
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
            // 三星 DeX 的多任务中心（Task Switcher）与通知/快捷设置/媒体面板（launcher Pot）
            // 都是覆盖窗口，不会进入 Activity 任务栈：应用可能仍在最上层，但视觉和触摸已被
            // 覆盖窗口接管。必须在应用前台也轮询窗口列表，否则通知栏盖在应用上时底部区域会被
            // 误当任务栏、多任务中心状态也会被清掉。空闲时不轮询，避免每 650ms 扫 180KB dump。
            if (recentlyTouched && now >= nextOverlayCheck) {
                nextOverlayCheck = now + 450L
                overlay = try {
                    DexWindowControl.overlayState(id)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    overlay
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
            val stateKey = "$pkg|${activity.orEmpty()}|shade=$notificationShade|switcher=$taskSwitcher"
            val desktop = isLauncher && !recents && !notificationShade
            if (!pkg.isNullOrEmpty() && stateKey != lastStateKey) {
                lastStateKey = stateKey
                DexDisplayState.setDesktopVisible(desktop)
                dexWallpaper?.requestRender()
                DexCarRepo.log(
                    "DEX: 副屏最上层=$pkg activity=${shortActivity(activity) ?: "?"} " +
                        "desktop=$desktop recents=$recents shade=$notificationShade switcher=$taskSwitcher " +
                        "fallback=${fastTask == null}",
                )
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
                    if (displayDpi == null) {
                        displayDpi = runCatching {
                            DexWindowControl.displayDensity(id, g.first, g.second)
                        }.getOrNull()
                    }
                    val staleDensity = DexWindowControl.isStaleTaskDensity(currentTask.densityDpi, displayDpi ?: 0)
                    val staleTries = staleDensityAttempts[pkg] ?: 0
                    val staleLast = staleDensityFixedAt[pkg] ?: 0L
                    if (staleDensity && staleTries < 3 && nowTs - staleLast > 20_000L) {
                        // 跨显示迁移的旧任务不重建布局：冷启动重建一个按副屏密度渲染的新任务。
                        staleDensityAttempts[pkg] = staleTries + 1
                        staleDensityFixedAt[pkg] = nowTs
                        DexCarRepo.log(
                            "DEX: 任务密度失配 pkg=$pkg task=${currentTask.taskId} " +
                                "taskDpi=${currentTask.densityDpi} displayDpi=$displayDpi → 冷启动重建 " +
                                "attempt=${staleTries + 1}",
                        )
                        val result = runCatching { DexWindowControl.relaunchFreshOnDisplay(id, pkg) }.getOrNull()
                        DexCarRepo.log("DEX: ${result ?: "relaunch failed pkg=$pkg"}")
                        fittedAt.remove(currentTask.taskId)
                        fitAttempts.remove(currentTask.taskId)
                    } else {
                        // 所有应用（含自动打开的地图）统一走通用窗口适配：
                        // 全屏任务由 fitTask 直接跳过（系统任务栏 inset 让位），freeform 才按需铺满，
                        // 不再对地图单独计算固定区域 / 反复 am task resize。
                        val first = fittedAt[currentTask.taskId]
                        val allowGrow = first == null || nowTs - first < 2_000
                        if (first == null) fittedAt[currentTask.taskId] = nowTs
                        val signature = "${currentTask.right}x${currentTask.bottom}@${currentTask.mode}"
                        val previous = fitAttempts[currentTask.taskId]
                        val sameBounds = previous != null && previous.first == signature
                        val coolingDown = sameBounds && nowTs - previous!!.second < 1_200L
                        val exhausted = sameBounds && previous!!.third >= 3
                        if (!coolingDown && !exhausted) {
                            val tries = if (sameBounds) previous!!.third + 1 else 1
                            fitAttempts[currentTask.taskId] = Triple(signature, nowTs, tries)
                            runCatching { DexWindowControl.fitTask(currentTask, g.first, g.second, g.third, allowGrow) }
                                .getOrNull()?.let { DexCarRepo.log("DEX: $it") }
                        }
                        if (fitAttempts.size > 16) {
                            fitAttempts.keys.retainAll(setOf(currentTask.taskId))
                        }
                    }
                }
            }
            // 轻量睡眠，触摸可立即唤醒；真正的 dumpsys 轮询按 nextTaskCheck 节流。
            kotlinx.coroutines.delay(120)
        }
    }

    /** DeX 通道的热档前基础码率：720p 8Mbps（50fps+ 10Mbps），更高分辨率按像素×帧率缩放。 */
    internal fun dexBaseBitrate(plan: io.github.q1029436821.dexcar.settings.VideoEncodingPlan): Int {
        val pixels = plan.width.toLong() * plan.height
        return if (pixels <= 1280L * 720L) {
            if (plan.fps >= 50) 10_000_000 else 8_000_000
        } else {
            (pixels * plan.fps / 10).coerceIn(8_000_000L, 40_000_000L).toInt()
        }
    }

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
        val baseDexFps = StreamThermalPolicy.effectiveDexFps(dexRefresh, declaredMaxFps)
        val thermalStatus = context.getSystemService(PowerManager::class.java)?.currentThermalStatus
            ?: PowerManager.THERMAL_STATUS_NONE
        val guard = BatteryThermalState.read(context)
        val thermal = StreamThermalPolicy.tuningFor(thermalStatus, guard)
        val lowPower = dex && SettingsStore.lowPowerVideo
        // 统一帧率：DeX 活跃态 30FPS 上限（再受车机声明/热档/低功耗约束），
        // 虚拟屏 refresh、编码器 plan.fps 与 Rust 配置使用同一个 dexFps。
        val dexFps = if (dex) {
            StreamThermalPolicy.dexActiveFps(dexRefresh, declaredMaxFps, lowPower, thermalStatus, guard)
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
            val encodeBitrate = if (dex) {
                (baseBitrate * thermal.bitrateScale).toLong().coerceAtLeast(1_500_000L).toInt()
            } else baseBitrate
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
        val trace = MainScreenFirstFrame.home(attempt, engineToken, ticket, reuse = false)
        c.traceFirstFrame(trace)
        DexCarRepo.log("CARUI: dex=$dex refresh=${refreshHz}Hz requested=${requested.width}x${requested.height}@${requested.fps} stream=${width}x${height}@${plan.fps} requested_fps=$engineRequestedFps declared_max_fps=${SettingsStore.receiverMaxFps} effective_fps=${requested.fps} base_dex_fps=$baseDexFps thermal=$thermalStatus profile=${thermal.label} charging=${guard.charging} batteryTempC=${guard.batteryTempC} encoder_fps=${plan.fps} dpi=$DPI bitrate=$chosenBitrate $encoder")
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
            created = SpikeShell.createDisplay(
                surface, width, height, DPI,
                SpikeShell.DEX_PUBLIC_FLAG, "dexcar-dex", refreshHz = refreshHz,
            )
            val virtualOk = created.startsWith("OK id=")
            dexOverlayNative = false
            DexCarRepo.log("DEX: virtual display result=$created")
            if (!virtualOk) {
                // 兼容旧 ROM / 自建虚拟屏仍被系统拒绝时的回退路径（会使用系统 OVERLAY 显示）。
                created = SpikeShell.createOverlayMirrorDisplay(
                    surface, width, height, DPI, "dexcar-dex", refreshHz,
                )
                dexOverlayNative = created.startsWith("OK id=")
                DexCarRepo.log("DEX: overlay mirror fallback result=$created")
            }
            val id = homeId(created)
            if (id <= 0) {
                release("dex wallpaper") { dexWallpaper?.release(); dexWallpaper = null }
                // 建屏失败时 dexActive 仍为 false，stopLocked 不会还原 Global 开关；
                // 必须在这里立即还原 prepareGlobalSettings 写入的开关，否则手机会一直
                // 停留在“外接屏强制桌面模式”，直到下一次成功连接的 restoreStale 才兜底。
                runCatching { DexDisplay.restore() }
                    .onFailure { DexCarRepo.log("DEX: 建屏失败后恢复系统设置失败 ${it.message}") }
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
            DexScreen.enter()
            val prepared = DexDisplay.prepare(id)
            dexTaskbarHeight = runCatching { DexWindowControl.taskbarHeight(context, id) }.getOrDefault(0)
            DexCarRepo.log(
                "DEX: display=$id ${width}x$height dpi=$DPI refresh=${refreshHz}Hz bitrate=$chosenBitrate " +
                    "taskbar=$dexTaskbarHeight prepare=$prepared",
            )
            launch = prepared
            // 桌面状态守护在 running=true 后启动：本类 scope 使用 Dispatchers.IO，
            // 若在这里先 launch，IO 线程可能在 running 置 true 前就检查到 false 并直接退出，
            // 导致 desktopVisible 永远停在 prepare() 的 true，所有应用的黑底都被壁纸 key 抠穿。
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
        appliedThermalLevel = if (dex) thermal.level else 0
        appliedThermalTuning = if (dex) thermal else StreamThermalPolicy.NORMAL
        streamBitrate = chosenBitrate
        streamInitialBitrate = if (dex) dexBaseBitrate(plan) else chosenBitrate
        thermalBitrateTarget = chosenBitrate
        thermalPlanLimitLogged = -1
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
            CarRecentsPanel.isOpen(displayId)) {
            val target = displayId
            lastDexTouchAt = SystemClock.uptimeMillis()
            scope.launch {
                val closed = CarRecentsPanel.closeAndAwait(target)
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
             */
            private suspend fun confirmHome(target: Int, initialWaitMs: Long = 140L): Pair<DexWindowControl.DeckTask?, Boolean> {
                kotlinx.coroutines.delay(initialWaitMs)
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
                if (CarRecentsPanel.isOpen(target)) return true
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
                // 自建多任务面板：直接结束面板 Activity，无需走系统 Quickstep 的兜底链。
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
             * 三星 Quickstep 的 RecentsActivity 在自建虚拟屏上只显示“N 个正在运行的应用程序”
             * 空壳（无图标/卡片/无法点击），因此这里完全不走系统 APP_SWITCH 或任务栏 Recents 点击，
             * 直接在我们的投屏副屏上启动本应用的 CarRecentsActivity。
             */
            private suspend fun openCustomRecents(target: Int): Boolean {
                val component = "io.github.q1029436821.dexcar/" + CarRecentsActivity::class.java.name
                // 必须在 am start 之前快照：Activity 可能比 shell 命令返回更早显示，watch 轮询
                // 会先把 desktopVisible 置 false，事后读取会把“从桌面打开”误记成“从应用打开”。
                val wasDesktop = DexDisplayState.desktopVisible
                val launch = runCatching {
                    SpikeDisplay.amStartComponentOnDisplay(target, component, clearTask = false)
                }.getOrElse { "exception:${it.javaClass.simpleName}:${it.message}" }
                val ok = launch.contains(" → exit=0 ")
                if (ok) {
                    // 面板启动是异步的：先记住原界面是否桌面，再立刻退出桌面鼠标语义，
                    // 防止首屏前几百毫秒触摸被误判；原样关闭回桌面时可用它即时恢复。
                    CarRecentsPanel.noteBeforeOpen(wasDesktop)
                    DexDisplayState.setOverlays(false, false)
                    DexDisplayState.markRecentsClosed()
                    DexDisplayState.setDesktopVisible(false)
                }
                DexCarRepo.log(
                    "DEX: recents panel launch display=$target ok=$ok detail=${launch.take(260)}",
                )
                if (!ok) return false
                val promoted = promoteRecentsPanel(target)
                if (!promoted) {
                    DexCarRepo.log("DEX: recents panel not promoted display=$target; leave for retry")
                }
                return promoted
            }

            /**
             * 把刚启动的多任务面板任务提升到全屏应用前方。
             *
             * 实测在百度地图/音乐全屏任务之上直接 `am start --display N --windowingMode 1`
             * 只会创建任务但不会改变任务栈顺序：日志里面板已 onCreate、任务列表也加载完成，
             * 但 top 仍是 com.baidu.BaiduMap/MapsActivity，用户在车机上完全看不到面板。
             * 这里复用切换应用时验证过的 `am task move-to-front`（必要时再 `am task focus`），
             * 每次操作后回读顶层任务，确保面板真正可见后才算完成。
             */
            private suspend fun promoteRecentsPanel(target: Int): Boolean {
                val startedAt = SystemClock.uptimeMillis()
                var taskId = -1
                var top: DexWindowControl.DeckTask? = null
                // 冷启动 Compose 面板在真机上约 1.2~1.6s 才 onCreate，之前只轮询 4×70ms，
                // 每次都得到 task=missing 并放弃，面板最终画在音乐/地图全屏任务后面看不到。
                // 持续等到面板任务真正出现（最多 4s），出现后立刻 move-to-front / focus。
                val deadline = startedAt + 4_000L
                var attempt = 0
                while (SystemClock.uptimeMillis() < deadline) {
                    kotlinx.coroutines.delay(if (attempt == 0) 80 else 110)
                    attempt++
                    val dump = runCatching {
                        ShizukuTools.exec(DexWindowControl.TASK_DUMP_COMMAND, 3_000).out
                    }.getOrDefault("")
                    taskId = CarRecentsPanel.findOwnRecentsTaskId(dump, target)
                    top = DexWindowControl.parseTopTaskFromActivities(dump, target)
                    if (taskId > 0) break
                }
                if (taskId <= 0) {
                    DexCarRepo.log(
                        "DEX: recents panel promote display=$target task=missing " +
                            "top=${topLabel(top)} attempts=$attempt costMs=${SystemClock.uptimeMillis() - startedAt}",
                    )
                    return false
                }
                var via = "already_top"
                if (!CarRecentsPanel.isRecentsTop(top)) {
                    via = "move_to_front"
                    val moved = runCatching {
                        ShizukuTools.exec("am task move-to-front $taskId", 3_500)
                    }.getOrNull()
                    for (poll in 0 until 3) {
                        kotlinx.coroutines.delay(150)
                        top = runCatching { DexWindowControl.topTaskFast(target) }.getOrNull()
                        if (CarRecentsPanel.isRecentsTop(top)) break
                    }
                    if (!CarRecentsPanel.isRecentsTop(top)) {
                        via = "move_to_front+focus"
                        val focused = runCatching {
                            ShizukuTools.exec("am task focus $taskId", 3_500)
                        }.getOrNull()
                        DexCarRepo.log(
                            "DEX: recents panel promote retry display=$target task=$taskId " +
                                "moveExit=${moved?.code} focusExit=${focused?.code}",
                        )
                        for (poll in 0 until 3) {
                            kotlinx.coroutines.delay(150)
                            top = runCatching { DexWindowControl.topTaskFast(target) }.getOrNull()
                            if (CarRecentsPanel.isRecentsTop(top)) break
                        }
                    }
                }
                val front = CarRecentsPanel.isRecentsTop(top)
                DexCarRepo.log(
                    "DEX: recents panel promote display=$target task=$taskId via=$via ok=$front " +
                        "top=${topLabel(top)} attempts=$attempt costMs=${SystemClock.uptimeMillis() - startedAt}",
                )
                return front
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
                        if (nav == null) {
                            val item = DexLockTaskbar.itemAt(target, x, width)
                            if (item == null) return@launch
                            val pkg = item.packageName
                            DexLockTaskbar.setActiveOptimistic(target, pkg)
                            val startedAt = SystemClock.uptimeMillis()
                            val result = try {
                                DexWindowControl.bringTaskToFront(item.task, target)
                            } catch (ce: CancellationException) {
                                throw ce
                            } catch (t: Throwable) {
                                "ERR:${t.javaClass.simpleName}:${t.message.orEmpty().take(80)}"
                            }
                            val costMs = SystemClock.uptimeMillis() - startedAt
                            DexLockTaskbar.requestRefresh()
                            DexCarRepo.log(
                                "DEX: lock_taskbar icon display=$target x=$x pkg=$pkg " +
                                    "label=${item.label} costMs=$costMs result=${result.take(160)}",
                            )
                            if (!result.startsWith("failed") && !result.startsWith("ERR")) {
                                // 乐观高亮已生效，这里只校准桌面/多任务状态，避免下一次触摸语义错位。
                                reconcileTaskbar(target, "lock-icon pkg=$pkg")
                            }
                            return@launch
                        }
                    }
                    val customBefore = CarRecentsPanel.isOpen(target)
                    val switcherBefore = DexDisplayState.taskSwitcherVisible ||
                        DexDisplayState.recentsLikelyOpen
                    val shadeBefore = DexDisplayState.notificationShadeVisible
                    // 锁屏补位任务栏激活时三键也必须走宿主逻辑（原生任务栏已隐藏，注入只会落空）。
                    if (dexOverlayNative && !lockBarActive) {
                        if (customBefore) {
                            val closed = CarRecentsPanel.closeAndAwait(target)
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
                                val closed = CarRecentsPanel.closeAndAwait(target)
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
                            // 自建虚拟屏三键由宿主处理。真机日志里用户点 HOME 的坐标多在 (94..123, 704..706)，
                            // 贴近任务栏下沿会导致原生点击不命中（RECENTS 用固定中心点一直有效）。
                            // 这里统一改点任务栏三键中心 (103, height - taskbarPx/2)，随后按
                            // 原生点击 → display 级 HOME 键 → input HOME → am SecondaryLauncher
                            // → 带 NEW_TASK|RESET_TASK flag 的桌面启动 → 聚焦副屏 Home 任务 → 移除挡路任务
                            // 逐级回读校验，避免某一步在 ROM 上只返回成功但不切换前台。
                            var customClosed: Boolean? = null
                            if (customBefore) {
                                customClosed = CarRecentsPanel.closeAndAwait(target)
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
                                        if (!home) {
                                            val mr = runCatching {
                                                ShizukuTools.exec("am task move-to-front $homeTaskId", 4_000)
                                            }.getOrNull()
                                            homeFocus += "/move(exit=${mr?.code})"
                                            val checkedMove = confirmHome(target, 100L)
                                            top = checkedMove.first
                                            home = checkedMove.second
                                            via = "move_home_task"
                                        }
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
                                        if (!home) {
                                            val mr = runCatching {
                                                ShizukuTools.exec("am task move-to-front $homeTaskId", 4_000)
                                            }.getOrNull()
                                            homeFocus += "/move(exit=${mr?.code})"
                                            val checkedMove = confirmHome(target, 100L)
                                            top = checkedMove.first
                                            home = checkedMove.second
                                            via = "move_home_task"
                                        }
                                    }
                                }
                                if (!home) {
                                    // 最后的兜底 C：把挡在 Home 前面的应用任务从任务栈移除，露出桌面。
                                    // 仅在系统 HOME 键、SecondaryLauncher、聚焦桌面任务都失败时执行。
                                    val topId = top?.taskId ?: -1
                                    if (topId > 0 && top?.packageName != DexWindowControl.LAUNCHER_PACKAGE) {
                                        val rr = runCatching {
                                            ShizukuTools.exec("am stack remove $topId", 5_000)
                                        }.getOrNull()
                                        removedTop = if (rr != null && rr.code == 0) topId else -1
                                        val checked = confirmHome(target, 160L)
                                        top = checked.first
                                        home = checked.second
                                        via = "remove_top_task"
                                    }
                                }
                                if (home) DexDisplayState.markRecentsClosed()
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
                            if (customBefore) {
                                val closed = CarRecentsPanel.closeAndAwait(target)
                                DexCarRepo.log(
                                    "DEX: taskbar nav=recents display=$target at=$x,$y action=custom-dismiss closed=$closed",
                                )
                                scope.launch { reconcileTaskbar(target, "recents-custom-dismiss closed=$closed") }
                                return@launch
                            }
                            if (switcherBefore && !lockBarActive) {
                                // 兼容旧 Quickstep 多任务页：若它意外还在前台，先走原收起兜底链。
                                // 锁屏补位任务栏下原生栏已隐藏，跳过这条会向栏后注入点击的路径。
                                val clicked = runCatching { SpikeShell.mouseClick(target, x, y) }
                                    .getOrDefault("ERR")
                                scope.launch {
                                    kotlinx.coroutines.delay(300)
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
                                kotlinx.coroutines.delay(120)
                            }
                            val launched = openCustomRecents(target)
                            if (launched) {
                                // 面板 Activity 会异步 onCreated → onOpened 接管状态，这里不再立即 reconcile，
                                // 避免面板还没显示时被回读成桌面并短暂恢复桌面鼠标语义。
                                return@launch
                            }
                            DexDisplayState.setOverlays(shadeStillOpen, false)
                            DexCarRepo.log(
                                "DEX: taskbar nav=recents display=$target at=$x,$y custom-panel launch failed",
                            )
                            reconcileTaskbar(target, "recents-open-custom failed")
                            return@launch
                        }
                        null -> Unit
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
                    handleDexFrame(frame, ::grantCurrent)
                    return@post
                }
                gesture.dispatch(frame, grant, grantCurrent() && MapController.touchPageStamp() == page) {
                    targetForDown(page, ::grantCurrent) { CarReceiverUi.state.value.screenOwned != false }
                }
            }
        }

        private fun handleDexFrame(frame: CarTouchFrame, current: () -> Boolean) {
            val target = displayId
            if (target <= 0 || !running || !current()) return
            if (frame.masked == MotionEvent.ACTION_DOWN) {
                dexDisplay = target
                lastDexTouchAt = SystemClock.uptimeMillis()
            }
            val lockBarActive = DexLockTaskbar.isActiveFor(target)
            val navAt = dexTaskbarNavAt(frame.x)
            val inBarY = inTaskbar(frame.y)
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
                desktopVisible = !CarRecentsPanel.isOpen(target) && !shadeBottomContent &&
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
            dexTouch.onFrame(target, event, frame)
        }

        fun retire() {
            // 退役标记与主线程的「右键最终校验 + 注入」共用同一把生命周期锁（dexTouch.markRetired）。
            dexTouch.markRetired {
                retired = true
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
        DexLockTaskbar.hide()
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
        release("dex wallpaper") {
            dexWallpaper?.release()
            dexWallpaper = null
        }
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
        appliedThermalLevel = 0
        appliedThermalTuning = StreamThermalPolicy.NORMAL
        streamFpsPolicy = null
        fpsDynamicUnsupported = false
        fpsIdleDisabled = false
        fpsAppliedLowPower = false
        fpsLastTarget = 0
        fpsLastVerifyUpdateAt = 0L
        fpsLastVerifyTarget = 0
        streamBitrate = 0
        streamInitialBitrate = 0
        thermalBitrateTarget = 0
        thermalPlanLimitLogged = -1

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
