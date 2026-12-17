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
    private const val LOW_POWER_STREAM_FPS = 30
    private const val INTERACTION_HOLD_MS = 2_000L
    private const val CONTENT_HOLD_MS = 1_200L
    private const val IDLE_CONFIRM_MS = 1_200L
    private const val DOWNGRADE_COOLDOWN_MS = 1_800L
    private const val FPS_VERIFY_DELAY_MS = 3_000L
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
    @Volatile private var lastDexBackAt = 0L
    @Volatile private var appliedThermalLevel = 0
    @Volatile private var streamFpsPolicy: AdaptiveRefreshPolicy? = null
    @Volatile private var fpsDynamicUnsupported = false
    @Volatile private var fpsIdleDisabled = false
    @Volatile private var fpsSustainedRebuildReason: String? = null
    @Volatile private var fpsAppliedLowPower = false
    @Volatile private var fpsLastTarget = 0
    @Volatile private var fpsLastVerifyUpdateAt = 0L
    @Volatile private var fpsLastVerifyTarget = 0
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
        suspend fun stopForRecovery(keepAudio: Boolean = false) {
            if (active()) onVideoStatus(null, false)
            stopLocked(keepAudio, preserveAudioRecovery = true)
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
        var pending = false
        var retryAt = 0L
        var lastScreenOffWakeCycle = -1L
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
                // 物理电源键熄屏会把 VirtualDisplay 推入 DOZE/DOZE_SUSPEND，合成随后停摆。
                // 亮度已被 DexScreen 压到 0 时，立刻唤醒系统只会让面板重新进入“黑但 interactive”的保活状态，
                // 从而避免 watchdog 反复拆建虚拟屏；每个熄屏周期只尝试一次，锁屏状态不抢唤醒。
                if (event?.first == Intent.ACTION_SCREEN_OFF && running && mainAlive && ShizukuTools.isReady &&
                    keyguard?.isDeviceLocked != true) {
                    val cycle = MapController.screenCycle
                    if (lastScreenOffWakeCycle != cycle) {
                        lastScreenOffWakeCycle = cycle
                        val wake = runCatching { ShizukuTools.exec("input keyevent 224", 3_000) }.getOrNull()
                        log("event=screen_off_wakeup cycle=$cycle exit=${wake?.code} err=${wake?.err?.take(80)}")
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
                    displayService === userService && displays != null && recovery == null) {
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
                    val blocked = lockRecovery.observe(uptime, keyguardShowing, displayOn, frameAt, window,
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
                val homeDisplayState = if (id > 0) displays?.getDisplay(id)?.state else null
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
                val thermalTuning = StreamThermalPolicy.tuningFor(thermalStatus)
                if (thermalStatus != previousThermalStatus) {
                    log("event=thermal status=$thermalStatus profile=${thermalTuning.label} " +
                        "appliedLevel=$appliedThermalLevel fpsCap=${thermalTuning.fpsCap ?: "none"}")
                    previousThermalStatus = thermalStatus
                }
                val thermalLevelIncreased = thermalTuning.level > appliedThermalLevel
                val lowPower = dexActive && running && SettingsStore.lowPowerVideo
                val lowPowerChanged = dexActive && running && lowPower != fpsAppliedLowPower
                var fpsRelief = false
                var fpsReliefReason: String? = null
                if (dexActive && running && id > 0 && recovery == null && !MapController.switchingVideoSource) {
                    val c = caster
                    val policy = streamFpsPolicy
                    if (c != null && policy != null) {
                        if (thermalLevelIncreased) appliedThermalLevel = thermalTuning.level
                        if (lowPowerChanged) fpsAppliedLowPower = lowPower
                        val effectiveThermal = StreamThermalPolicy.tuningFor(appliedThermalLevel)
                        val activeCap = minOf(plan.fps, effectiveThermal.fpsCap ?: plan.fps,
                            if (fpsAppliedLowPower) LOW_POWER_STREAM_FPS else plan.fps).coerceIn(1, 120)
                        val previousCap = policy.maxFps
                        if (activeCap != previousCap) {
                            policy.updateMaxFps(SystemClock.uptimeMillis(), activeCap)
                            log("CARUI-FPS: active_cap=$activeCap previous=$previousCap thermal=$thermalStatus " +
                                "profile=${effectiveThermal.label} lowPower=${fpsAppliedLowPower} plan=${plan.fps}")
                            if (thermalLevelIncreased || lowPowerChanged) {
                                fpsSustainedRebuildReason = if (lowPowerChanged) {
                                    if (lowPower) "low_power" else "low_power_off"
                                } else "thermal"
                            }
                        }
                        val nowUptime = SystemClock.uptimeMillis()
                        val target = if (fpsIdleDisabled || fpsDynamicUnsupported) activeCap else policy.targetFps(nowUptime)
                        if (target != fpsLastTarget) {
                            val previousTarget = fpsLastTarget
                            val ok = if (fpsDynamicUnsupported) false else c.updateFrameRate(target)
                            fpsLastTarget = target
                            fpsLastVerifyTarget = target
                            fpsLastVerifyUpdateAt = if (ok) SystemClock.elapsedRealtime() else 0L
                            if (!ok) {
                                fpsDynamicUnsupported = true
                                if (target < activeCap) fpsIdleDisabled = true
                                fpsLastTarget = activeCap
                                log("CARUI-FPS: dynamic update rejected target=$target previous=$previousTarget; " +
                                    "sustained changes use controlled rebuild")
                            } else {
                                if (target == activeCap) fpsSustainedRebuildReason = null
                                log("CARUI-FPS: target=$target previous=$previousTarget activeCap=$activeCap " +
                                    "thermal=$thermalStatus lowPower=${fpsAppliedLowPower}")
                            }
                        }
                        if (fpsLastVerifyUpdateAt > 0L &&
                            SystemClock.elapsedRealtime() - fpsLastVerifyUpdateAt >= FPS_VERIFY_DELAY_MS) {
                            val actual = c.lastMeasuredOutputFps
                            val requested = fpsLastVerifyTarget
                            fpsLastVerifyUpdateAt = 0L
                            if (actual > 0.0 && requested > 0 && actual > requested * 1.35 + 2.0) {
                                if (requested < activeCap) {
                                    fpsIdleDisabled = true
                                    val reverted = if (!fpsDynamicUnsupported) c.updateFrameRate(activeCap) else false
                                    if (!reverted) fpsDynamicUnsupported = true
                                    fpsLastTarget = activeCap
                                    log("CARUI-FPS: idle dynamic ineffective requested=$requested " +
                                        "actual=${"%.1f".format(actual)}; keep active_cap=$activeCap reverted=$reverted")
                                } else if (activeCap < plan.fps || fpsSustainedRebuildReason != null) {
                                    fpsSustainedRebuildReason = fpsSustainedRebuildReason ?: "thermal"
                                    log("CARUI-FPS: sustained dynamic ineffective requested=$activeCap " +
                                        "actual=${"%.1f".format(actual)}; rebuild fallback")
                                    fpsDynamicUnsupported = true
                                }
                            }
                        }
                        if (fpsSustainedRebuildReason != null && fpsDynamicUnsupported) {
                            fpsRelief = true
                            fpsReliefReason = fpsSustainedRebuildReason
                        }
                    }
                }
                val deferHomeRepair = privateHomeUnavailable && sourcePage.map && originalService === userService && pending
                if ((pending || stalled || retryFrame || fpsRelief || encoderFatal != null) &&
                    recovery == null && mainAlive && now >= retryAt &&
                    !MapController.switchingVideoSource && !deferHomeRepair) {
                    val stalledSource = !pending && !fpsRelief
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
                            val result = if (fpsRelief) {
                                lifecycle.start(ticket, ::active, { stopForRecovery(keepAudio = true) }) {
                                    if (!running || displayId != id) return@start null
                                    log("recovery rebuilding source reason=fps_${fpsReliefReason ?: "thermal"} " +
                                        "status=$thermalStatus profile=${thermalTuning.label} oldDisplayId=$id")
                                    stopForRecovery(keepAudio = true)
                                    startLocked(app, ticket, attempt, keepAudio = true, current = ::active)
                                }
                            } else if (stalledSource) {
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
                                    stopForRecovery(keepAudio = true)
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
        var lastWallpaperSig = DexWallpaperCompositor.wallpaperSignature(context)
        var nextWallpaperCheck = 0L
        while (running && displayId == id) {
            val now = android.os.SystemClock.uptimeMillis()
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
            // `am stack list` 里桌面与多任务中心同为 com.sec.android.app.launcher，
            // 必须带上 Activity 名（SecondaryLauncher vs RecentsActivity）才能区分；
            // 旧格式缺少 activity 时回退完整 dumpsys 读一次。
            val fallbackTask = if (fastTask == null ||
                (fastTask.packageName == DexWindowControl.LAUNCHER_PACKAGE && fastTask.activity == null)) {
                runCatching { DexWindowControl.topTask(id) }.getOrNull()
            } else null
            val pkg = fastTask?.packageName ?: fallbackTask?.packageName
            val activity = fastTask?.activity ?: fallbackTask?.activity
            val stateKey = "$pkg|${activity.orEmpty()}"
            if (pkg != null && stateKey != lastStateKey) {
                lastStateKey = stateKey
                val recents = pkg == DexWindowControl.LAUNCHER_PACKAGE &&
                    activity?.contains("RecentsActivity", ignoreCase = true) == true
                val desktop = pkg == DexWindowControl.LAUNCHER_PACKAGE && !recents
                DexDisplayState.setDesktopVisible(desktop)
                dexWallpaper?.requestRender()
                DexCarRepo.log(
                    "DEX: 副屏最上层=$pkg activity=${shortActivity(activity) ?: "?"} " +
                        "desktop=$desktop recents=$recents fallback=${fastTask == null}",
                )
            }
            if (fastTask != null && pkg != DexWindowControl.LAUNCHER_PACKAGE) {
                if (geo == null) geo = runCatching { DexWindowControl.geometry(context, id) }.getOrNull()
                geo?.let { g ->
                    val nowTs = android.os.SystemClock.uptimeMillis()
                    val first = fittedAt[fastTask.taskId]
                    val allowGrow = first == null || nowTs - first < 2_000
                    if (first == null) fittedAt[fastTask.taskId] = nowTs
                    runCatching { DexWindowControl.fitTask(fastTask, g.first, g.second, g.third, allowGrow) }
                        .getOrNull()?.let { DexCarRepo.log("DEX: $it") }
                }
            }
            kotlinx.coroutines.delay(400)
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
        val thermal = StreamThermalPolicy.tuningFor(thermalStatus)
        val lowPower = dex && SettingsStore.lowPowerVideo
        // 统一帧率：DeX 活跃态 30FPS 上限（再受车机声明/热档/低功耗约束），
        // 虚拟屏 refresh、编码器 plan.fps 与 Rust 配置使用同一个 dexFps。
        val dexFps = if (dex) {
            StreamThermalPolicy.dexActiveFps(dexRefresh, declaredMaxFps, lowPower, thermalStatus)
        } else baseDexFps
        val engineRequestedFps = if (dex) dexFps else configuredFps
        val refreshHz = if (dex) dexFps else 60
        val requested = if (dex) {
            val w = SettingsStore.videoWidth.coerceIn(1280, 3840)
            val h = SettingsStore.videoHeight.coerceIn(720, 2160)
            // 逻辑密度按短边 720px=180dpi 等比换算（720p=180、1080p=270、1440p=360），
            // 让虚拟屏始终保持宽屏布局（最短边 ≥600dp），避免应用被识别成手机界面；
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
            val baseBitrate = if (dex) {
                val pixels = candidate.width.toLong() * candidate.height
                if (pixels <= 1280L * 720L) {
                    if (candidate.fps >= 50) 10_000_000 else 8_000_000
                } else {
                    (pixels * candidate.fps / 10).coerceIn(8_000_000L, 40_000_000L).toInt()
                }
            } else candidate.bitrate
            val encodeBitrate = if (dex) {
                (baseBitrate * thermal.bitrateScale).toLong().coerceAtLeast(2_000_000L).toInt()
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
        DexCarRepo.log("CARUI: dex=$dex refresh=${refreshHz}Hz requested=${requested.width}x${requested.height}@${requested.fps} stream=${width}x${height}@${plan.fps} requested_fps=$engineRequestedFps declared_max_fps=${SettingsStore.receiverMaxFps} effective_fps=${requested.fps} base_dex_fps=$baseDexFps thermal=$thermalStatus profile=${thermal.label} encoder_fps=${plan.fps} dpi=$DPI bitrate=$chosenBitrate $encoder")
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
            // DeX 模式不需要自绘首页：直接创建 public 虚拟屏并交给系统 DeX。
            val wallpaper = DexWallpaperCompositor.loadWallpaper(context)
            DexCarRepo.log(
                "DEX: 壁纸加载 path=${CarUiSettings.dexWallpaperPath} ok=${wallpaper != null} " +
                    "signature=${DexWallpaperCompositor.wallpaperSignature(context)}",
            )
            var displaySurface = surface
            // 始终接入合成层：即使连接时还没有壁纸，会话期间在 DeX 桌面长按设置的壁纸
            // 也能通过轮询刷新透出来（没有壁纸时 key=0，等价于直通 DeX 画面）。
            val compositor = DexWallpaperCompositor.create(surface, width, height)
            if (compositor != null) {
                wallpaper?.let { compositor.setWallpaper(it) }
                dexWallpaper = compositor
                displaySurface = compositor.surface
                DexCarRepo.log(
                    "DEX: 壁纸合成已接入 ${width}x$height path=${CarUiSettings.dexWallpaperPath} " +
                        "wallpaper=${wallpaper != null}",
                )
            } else {
                DexCarRepo.log("DEX: 壁纸合成不可用，回退直连编码器")
            }
            created = SpikeShell.createDisplay(
                displaySurface, width, height, DPI,
                SpikeShell.DEX_PUBLIC_FLAG, "dexcar-dex", refreshHz = refreshHz,
            )
            val id = homeId(created)
            if (id <= 0) {
                release("dex wallpaper") { dexWallpaper?.release(); dexWallpaper = null }
                c.stop()
                caster = null
                return "shell 建屏失败: $created（bind=$bind）"
            }
            displayId = id
            shellHomeDisplayId = id
            displayService = boundService
            dexActive = true
            runCatching { DexSettingsJournal.restoreStale() }
                .onSuccess { r -> DexCarRepo.log("DEX: 旧记录处理结果=$r") }
            DexScreen.enter()
            val prepared = DexDisplay.prepare(id)
            DexCarRepo.log("DEX: display=$id ${width}x$height dpi=$DPI refresh=${refreshHz}Hz bitrate=$chosenBitrate prepare=$prepared")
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
        fpsIdleDisabled = false
        fpsSustainedRebuildReason = null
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

    internal fun onConsoleKey(key: CarConsoleKey) {
        val receiver = CarReceiverUi.state.value
        if (!running || (receiver.allowsFocusTransfer && receiver.phoneFocus == false)) return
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
                runCatching { DexWindowControl.topTaskFast(target) }.getOrNull()?.let { return it }
                val top = runCatching { DexWindowControl.topTask(target) }.getOrNull() ?: return null
                val pkg = top.packageName ?: return null
                return DexWindowControl.DeckTask(top.taskId ?: -1, pkg, 0, 0, top.activity)
            }

            private fun topLabel(task: DexWindowControl.DeckTask?): String {
                if (task == null) return "null"
                val act = CarUiCaster.shortActivity(task.activity) ?: "?"
                return "${task.packageName}/$act"
            }

            /** 按返回键关闭多任务中心；优先 display 级 BACK 键，失败再用 input 兜底。 */
            private suspend fun dismissRecents(target: Int): Boolean {
                val viaKey = runCatching {
                    SpikeShell.consoleKey(target, android.view.KeyEvent.KEYCODE_BACK, 0)
                }.getOrDefault("ERR")
                kotlinx.coroutines.delay(240)
                if (!DexWindowControl.isRecentsTask(currentTop(target))) {
                    DexCarRepo.log("DEX: recents dismiss display=$target via=consoleKey result=$viaKey")
                    return true
                }
                val fallback = runCatching {
                    ShizukuTools.exec("input -d $target keyevent KEYCODE_BACK", 4_000)
                }.getOrNull()
                kotlinx.coroutines.delay(240)
                if (!DexWindowControl.isRecentsTask(currentTop(target))) {
                    DexCarRepo.log(
                        "DEX: recents dismiss display=$target via=consoleKey result=$viaKey " +
                            "fallbackExit=${fallback?.code} closed=true",
                    )
                    return true
                }
                // 最后兜底：直接在副屏拉起 SecondaryLauncher，至少让桌面重新接管焦点，
                // 不再被 RecentsActivity 压住导致所有任务栏图标都点不开。
                val home = runCatching {
                    ShizukuTools.exec(
                        "am start -a android.intent.action.MAIN -c android.intent.category.SECONDARY_HOME " +
                            "-n com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher " +
                            "--display $target --user 0",
                        6_000,
                    )
                }.getOrNull()
                kotlinx.coroutines.delay(280)
                val closed = !DexWindowControl.isRecentsTask(currentTop(target))
                DexCarRepo.log(
                    "DEX: recents dismiss display=$target via=consoleKey result=$viaKey " +
                        "fallbackExit=${fallback?.code} homeExit=${home?.code} closed=$closed",
                )
                return closed
            }

            private suspend fun launchTaskbarNav(target: Int, nav: DexTaskbarNav): Boolean {
                val cmd = when (nav) {
                    DexTaskbarNav.HOME ->
                        "am start -a android.intent.action.MAIN -c android.intent.category.SECONDARY_HOME " +
                            "-n com.sec.android.app.launcher/com.honeyspace.dexservice.SecondaryLauncher " +
                            "--display $target --user 0"
                    DexTaskbarNav.RECENTS ->
                        "am start -n com.sec.android.app.launcher/com.android.quickstep.RecentsActivity " +
                            "--display $target --user 0"
                    DexTaskbarNav.BACK -> return false
                }
                return try {
                    val r = ShizukuTools.exec(cmd, 6_000)
                    DexCarRepo.log(
                        "DEX: taskbar nav=${nav.name.lowercase()} display=$target via=am exit=${r.code} " +
                            "out=${r.out.take(160)} err=${r.err.take(160)}",
                    )
                    r.ok
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    DexCarRepo.log(
                        "DEX: taskbar nav=${nav.name.lowercase()} display=$target via=am " +
                            "err=${t.javaClass.simpleName}: ${t.message}",
                    )
                    false
                }
            }

            override fun taskbarTap(target: Int, x: Int, y: Int) {
                scope.launch {
                    // 自建虚拟屏（无 OWN_FOCUS/SHOULD_SHOW_SYSTEM_DECORATIONS）上，系统任务栏的
                    // Home/Recents 会被三星桌面路由到 display 0（手机主屏），副屏看起来没反应；
                    // 而 RecentsActivity 一旦留在最前，同包名 launcher 会被误判成桌面，壁纸 key
                    // 把卡片背景抠穿、后续点击也被拦截。这里统一处理三键并优先关闭 Recents。
                    val nav = dexTaskbarNavAt(x)
                    var topBefore = currentTop(target)
                    val recentsBefore = DexWindowControl.isRecentsTask(topBefore)
                    if (nav == DexTaskbarNav.BACK) {
                        if (recentsBefore) {
                            val closed = dismissRecents(target)
                            val topAfter = currentTop(target)
                            DexCarRepo.log(
                                "DEX: taskbar nav=back display=$target at=$x,$y recents=true " +
                                    "closed=$closed topAfter=${topLabel(topAfter)}",
                            )
                        } else {
                            // 复用中控返回键的双击退出逻辑：单击返回，快速双击 force-stop 前台应用。
                            CarUiCaster.onConsoleKey(CarConsoleKey.BACK)
                            kotlinx.coroutines.delay(260)
                            val topAfter = currentTop(target)
                            DexCarRepo.log(
                                "DEX: taskbar nav=back display=$target at=$x,$y input=console " +
                                    "topBefore=${topLabel(topBefore)} topAfter=${topLabel(topAfter)}",
                            )
                        }
                        return@launch
                    }
                    if (nav != null) {
                        if (nav == DexTaskbarNav.RECENTS && recentsBefore) {
                            val closed = dismissRecents(target)
                            val topAfter = currentTop(target)
                            DexCarRepo.log(
                                "DEX: taskbar nav=recents display=$target at=$x,$y action=dismiss " +
                                    "closed=$closed topAfter=${topLabel(topAfter)}",
                            )
                            return@launch
                        }
                        if (nav == DexTaskbarNav.HOME && recentsBefore) {
                            val closed = dismissRecents(target)
                            DexCarRepo.log("DEX: taskbar nav=home display=$target recentsDismissed=$closed")
                            topBefore = currentTop(target)
                            kotlinx.coroutines.delay(120)
                        }
                        if (nav == DexTaskbarNav.RECENTS) {
                            // 先走 display 级 APP_SWITCH，让系统自己打开原生多任务中心（可触摸操作）。
                            val key = runCatching {
                                SpikeShell.consoleKey(target, android.view.KeyEvent.KEYCODE_APP_SWITCH, 0)
                            }.getOrDefault("ERR")
                            kotlinx.coroutines.delay(300)
                            val afterKey = currentTop(target)
                            if (DexWindowControl.isRecentsTask(afterKey)) {
                                DexCarRepo.log(
                                    "DEX: taskbar nav=recents display=$target at=$x,$y via=app_switch " +
                                        "result=$key topAfter=${topLabel(afterKey)}",
                                )
                                return@launch
                            }
                            DexCarRepo.log(
                                "DEX: taskbar nav=recents display=$target at=$x,$y via=app_switch " +
                                    "result=$key topAfter=${topLabel(afterKey)} fallback=am",
                            )
                        }
                        if (launchTaskbarNav(target, nav)) {
                            kotlinx.coroutines.delay(300)
                            var topAfter = currentTop(target)
                            var extra = ""
                            if (nav == DexTaskbarNav.HOME && !DexWindowControl.isLauncherHome(topAfter)) {
                                // am start 偶发被顶层任务延迟/拦截时，再补一次 display 级 HOME 键。
                                val key = runCatching {
                                    SpikeShell.consoleKey(target, android.view.KeyEvent.KEYCODE_HOME, 0)
                                }.getOrDefault("ERR")
                                kotlinx.coroutines.delay(260)
                                topAfter = currentTop(target)
                                extra = " homeKey=$key"
                            }
                            DexCarRepo.log(
                                "DEX: taskbar nav=${nav.name.lowercase()} display=$target at=$x,$y " +
                                    "via=am topBefore=${topLabel(topBefore)} topAfter=${topLabel(topAfter)}$extra",
                            )
                            return@launch
                        }
                    }
                    if (DexWindowControl.isRecentsTask(topBefore)) {
                        // 多任务中心卡在最前会拦住任务栏图标点击：先按返回关闭它再点图标。
                        val closed = dismissRecents(target)
                        DexCarRepo.log("DEX: taskbar dismiss recents before tap display=$target closed=$closed")
                        kotlinx.coroutines.delay(160)
                        topBefore = currentTop(target)
                    }
                    // 三星 DeX 任务栏忽略注入触摸，只接受注入的鼠标事件：
                    // 这里必须走 SpikeShell.mouseClick，和桌面左键同一套注入通道。
                    val result = SpikeShell.mouseClick(target, x, y)
                    kotlinx.coroutines.delay(280)
                    val topAfter = currentTop(target)
                    DexCarRepo.log(
                        "DEX: taskbar tap display=$target at=$x,$y input=mouse result=$result " +
                            "topBefore=${topLabel(topBefore)} topAfter=${topLabel(topAfter)}",
                    )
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
            if (frame.masked == MotionEvent.ACTION_DOWN) dexDisplay = target
            val event = DexTouchStateMachine.Event(
                action = frame.masked,
                pointerCount = frame.pointerCount,
                x = frame.x,
                y = frame.y,
                time = SystemClock.uptimeMillis(),
                desktopVisible = DexDisplayState.desktopVisible,
                inTaskbar = inTaskbar(frame.y),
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
    ) {
        if (!keepAudio) release("audio") { CarAudioCapture.stop(resetRecovery = !preserveAudioRecovery) }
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
        displayService = null
        release("encoder") { caster?.stop() }
        caster = null
        running = false
        videoEncoding = null
        appliedThermalLevel = 0
        streamFpsPolicy = null
        fpsDynamicUnsupported = false
        fpsIdleDisabled = false
        fpsSustainedRebuildReason = null
        fpsAppliedLowPower = false
        fpsLastTarget = 0
        fpsLastVerifyUpdateAt = 0L
        fpsLastVerifyTarget = 0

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
