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
                // Try the actual attached outputs before latching the lock fallback. Never power
                // a parked display, private Presentation, or a different UserService's display.
                if ((keyguardShowing || interactive == false) && running && mainAlive && userService != null &&
                    displayService === userService && displays != null && recovery == null) {
                    fun stillCurrent() = active() && running && displayId == id && displayService === userService &&
                        MapController.screenCycle == observedCycle && ShizukuTools.isReady &&
                        SpikeShell.userServiceBinder === userService &&
                        (keyguard?.isKeyguardLocked == true || power?.isInteractive == false)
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
                val watchFrames = !MapController.switchingVideoSource &&
                    !(keyguardShowing && (homeCovered || privateHome == null && MapController.mapPausedForLock))
                val stalled = watchdog.observe(now, running && recovery == null && online && watchFrames,
                    pipeline.sourceUnits, pipeline.writtenFrames)
                val retryFrame = !running && online && watchFrames && watchdog.shouldRetry(now)
                val deferHomeRepair = privateHomeUnavailable && sourcePage.map && originalService === userService && pending
                if ((pending || stalled || retryFrame) && recovery == null && mainAlive && now >= retryAt &&
                    !MapController.switchingVideoSource && !deferHomeRepair) {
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
                                        MapController.switchingVideoSource || MapController.touchPageStamp() != sourcePage ||
                                        latest.generation != pipeline.generation ||
                                        latest.rebuilds != pipeline.rebuilds ||
                                        latest.sourceUnits != pipeline.sourceUnits) return@start null
                                    if (privateHome != null && !keyguardShowing && !sourcePage.map) {
                                        privateFallbackTicket = ticket
                                    }
                                    frameRestartStarted = true
                                    log("recovery rebuilding source reason=frame_stall retry=$retryFrame oldDisplayId=$id sourceUnits=${latest.sourceUnits} writtenFrames=${latest.writtenFrames}")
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
            activityDiagnostics.cancel()
            activitySamples.close()
            recovery?.cancel()
            if (registered) app.unregisterReceiver(receiver)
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
        val dexFpsCap = 120
        val declaredMaxFps = SettingsStore.receiverMaxFps
        val dexFps = (if (dexRefresh >= 120) {
            declaredMaxFps ?: dexFpsCap
        } else minOf(dexRefresh, declaredMaxFps ?: dexRefresh)).coerceAtMost(dexFpsCap)
        val refreshHz = if (dex) dexFps else 60
        val requested = if (dex) {
            val w = SettingsStore.videoWidth.coerceIn(1280, 3840)
            val h = SettingsStore.videoHeight.coerceIn(720, 2160)
            // 逻辑密度按短边 720px=160dpi 等比换算（720p=160、1080p=240、1440p=320），
            // 让虚拟屏始终保持宽屏布局（最短边 ≥600dp），避免应用被识别成手机界面；
            // 同时统一各小组件的 density 换算，避免字体一大一小。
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
            val encodeBitrate = if (dex) {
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
            // 桌面状态守护：从任务栏点应用、或按返回回到桌面时同步“桌面是否在前”。
            scope.launch {
                var lastPkg: String? = null
                var geo: Triple<Int, Int, Int>? = null
                val fittedAt = HashMap<Int, Long>()
                var lastWallpaperSig = DexWallpaperCompositor.wallpaperSignature(context)
                var nextWallpaperCheck = 0L
                while (running && displayId == id) {
                    val now = SystemClock.uptimeMillis()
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
                    val task = runCatching { DexWindowControl.topTaskFast(id) }.getOrNull()
                    if (task != null) {
                        val pkg = task.packageName
                        if (pkg != lastPkg) {
                            lastPkg = pkg
                            val desktop = pkg == "com.sec.android.app.launcher"
                            DexDisplayState.setDesktopVisible(desktop)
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
        running = true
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

        override fun onTouchFrame(engineGeneration: Long, screenGrant: Long, canvasWidth: Int, canvasHeight: Int,
                                  action: Int, pointers: IntArray) {
            if (retired || engineGeneration != engineToken) return
            val frame = CarTouchFrame.fromNative(action, pointers) ?: return
            if (frame.masked != MotionEvent.ACTION_CANCEL && (canvasWidth != width || canvasHeight != height)) return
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
