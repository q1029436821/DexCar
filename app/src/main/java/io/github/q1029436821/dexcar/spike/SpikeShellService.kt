package io.github.q1029436821.dexcar.spike

import android.annotation.SuppressLint
import android.app.WallpaperManager
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.hardware.display.VirtualDisplayConfig
import android.os.Build
import android.os.DeadObjectException
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.os.UserHandle
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.InputDevice
import android.view.InputEvent
import android.view.MotionEvent
import android.view.Surface
import io.github.q1029436821.dexcar.BuildConfig
import io.github.q1029436821.dexcar.carui.AmapEntry
import io.github.q1029436821.dexcar.carui.DexWindowControl
import io.github.q1029436821.dexcar.carui.MapPresentation
import io.github.q1029436821.dexcar.carui.amapStartArguments
import java.lang.reflect.Method
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

internal class ShellHostContext<T : Any>(
    initial: T?,
    private val uid: (T) -> Int,
    private val packageForCaller: (String, Int) -> T?,
) {
    private val expectedUid = initial?.let(uid)
    // Shizuku 13 can supply an Application with the profile's UID but the shell's user-0
    // PackageManager. Resolve a fresh package context for secondary users before publishing it.
    @Volatile var context: T? = initial?.takeIf { uid(it) in 0 until 100_000 }
        private set

    @Synchronized fun authorize(callerUid: Int): Boolean {
        if (expectedUid != null && expectedUid != callerUid) return false
        context?.let { return uid(it) == callerUid }
        val resolved = packageForCaller(BuildConfig.APPLICATION_ID, callerUid) ?: return false
        if (uid(resolved) != callerUid) return false
        context = resolved
        return true
    }
}

/**
 * SPIKE-P0：跑在 **Shizuku UserService** 进程里的最小 shell 端。
 *
 * 为什么需要它：Android 14+ 起，普通 App 建「非 OWN_CONTENT_ONLY」虚拟屏会被当成屏幕共享，
 * 直接 `SecurityException: Requires CAPTURE_VIDEO_OUTPUT`；而要让副屏能接受触摸/拥有焦点，
 * 还需要 `SUPPORTS_TOUCH | OWN_FOCUS | TRUSTED` 这些隐藏 flag。shell UID 具备
 * `CAPTURE_VIDEO_OUTPUT` / `ADD_MIRROR_DISPLAY`，且非 App UID 不受 hidden-API 限制——
 * 所以把「建屏」这一步搬到 shell 进程（与 headless-android / ShadowAuto 同款做法）。
 *
 * 进程模型：Shizuku 用 app_process 以 shell 身份加载本类并实例化；它不是 Android Service，
 * 通过客户端 Binder 的死亡通知释放虚拟屏，即使 App 被更新或强制退出。
 */
class SpikeShellService @JvmOverloads constructor(context: Context? = null) : ISpikeShell.Stub() {
    init {
        serviceInstance = this
    }

    private val hostContext = ShellHostContext(context?.takeIf { it.packageName == BuildConfig.APPLICATION_ID },
        { it.applicationInfo.uid }, ::packageContextForCaller)
    private val appContext: Context? get() = hostContext.context

    override fun divertedPlaybackCounts(): IntArray {
        val context = appContext ?: return intArrayOf()
        val uid = context.applicationInfo.uid
        if (android.os.Binder.getCallingUid() != uid) return intArrayOf()
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            val audio = checkNotNull(context.getSystemService(android.media.AudioManager::class.java))
            io.github.q1029436821.dexcar.yadea.HeadsetPlayback.divertedCounts(audio, uid)
        } catch (_: Exception) {
            intArrayOf()
        } finally {
            android.os.Binder.restoreCallingIdentity(identity)
        }
    }

    private val callAudioLifetime = CallAudioServiceLifetime()
    private val idle = ShellServiceIdle(SystemClock.elapsedRealtime(), IDLE_TIMEOUT_MS)
    private val idleExecutor = Executors.newSingleThreadScheduledExecutor { task ->
        Thread(task, "dexcar-shell-idle").apply { isDaemon = true }
    }
    private val hostLock = Any()
    private val hostDeath = IBinder.DeathRecipient { stopForServiceExit("host_died") }
    private var host: IBinder? = null
    private val callAudioBrokerLock = Any()
    private val callAudioBrokerDeath = IBinder.DeathRecipient { stopForServiceExit("shizuku_died") }
    @Volatile private var callAudioBroker: IBinder? = null
    private val lockTaskbarLock = Any()
    @Volatile private var lockTaskbar: ShellLockTaskbar? = null
    private var lockTaskbarDisplayId = -1
    private var lockTaskbarHeightPx = -1

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        // Shizuku invokes this reserved transaction when replacing or removing a UserService.
        if (code == IBinder.LAST_CALL_TRANSACTION - 100) {
            data.enforceInterface(ISpikeShell.DESCRIPTOR)
            if (android.os.Binder.getCallingUid() != Process.myUid()) return false
            stopForServiceExit("shizuku_destroyed")
            return true
        }
        if (code !in IBinder.FIRST_CALL_TRANSACTION..IBinder.LAST_CALL_TRANSACTION) {
            return super.onTransact(code, data, reply, flags)
        }
        if (!hostContext.authorize(android.os.Binder.getCallingUid()))
            throw SecurityException("DexCar UserService caller UID mismatch")
        if (!idle.begin()) throw DeadObjectException()
        return try { super.onTransact(code, data, reply, flags) }
        finally { idle.end(SystemClock.elapsedRealtime()) }
    }

    private fun retireIfIdle() {
        val checkStarted = SystemClock.elapsedRealtime()
        val displayInUse = synchronized(lock) { displays.isNotEmpty() || physicalScreenOff }
        if (displayInUse || playbackAudio.hasActiveCapture() || splitPlaybackAudio.hasActiveCapture() ||
            wifiSelection.hasActiveLease() || bluetoothDiscovery.hasActiveLease() ||
            (callAudio.isInitialized() && callAudio.value.hasActiveResources())) {
            idle.noteBusy(SystemClock.elapsedRealtime())
            return
        }
        // A Binder call may have arrived while we checked the resources.
        if (idle.tryRetire(checkStarted)) stopForServiceExit("idle")
    }

    private fun stopForServiceExit(reason: String) {
        if (!callAudioLifetime.startStopping()) return
        idle.stop()
        idleExecutor.shutdown()
        Log.i(TAG, "USER-SERVICE: retiring reason=$reason pid=${Process.myPid()}")
        Thread({
            // If AudioService is stuck, process exit releases the OFD lock and preserves the journal.
            SystemClock.sleep(750)
            Process.killProcess(Process.myPid())
        }, "dexcar-shell-exit").apply { isDaemon = true; start() }
        Thread({
            runCatching { wifiSelection.stopActive() }
        }, "dexcar-shell-wifi-cleanup").apply { isDaemon = true; start() }
        Thread({
            if (callAudio.isInitialized()) callAudio.value.stopForServiceExit()
            runCatching { stopAudioCapture() }
            runCatching { releaseDisplay() }
            runCatching { bluetoothDiscovery.stopActive() }
        }, "dexcar-shell-cleanup").apply { isDaemon = true; start() }
    }

    override fun attachHost(host: IBinder?): Boolean {
        if (host == null || android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return false
        return synchronized(hostLock) {
            if (callAudioLifetime.stopping) return@synchronized false
            val attached = this.host
            if (attached != null) return@synchronized attached == host && host.isBinderAlive
            runCatching { host.linkToDeath(hostDeath, 0) }.getOrElse {
                stopForServiceExit("host_unavailable")
                return@synchronized false
            }
            callAudioLifetime.whileRunning { this.host = host } != null
        }
    }

    override fun attachCallAudioBroker(broker: IBinder?): Boolean {
        if (broker == null || android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return false
        return synchronized(callAudioBrokerLock) {
            if (callAudioLifetime.stopping) return@synchronized false
            val attached = callAudioBroker
            if (attached != null) return@synchronized attached == broker && broker.isBinderAlive
            // A broker crash cannot send the reserved destroy transaction to its UserService.
            runCatching { broker.linkToDeath(callAudioBrokerDeath, 0) }.getOrElse {
                stopForServiceExit("shizuku_unavailable")
                return@synchronized false
            }
            callAudioLifetime.whileRunning { callAudioBroker = broker } != null
        }
    }

    private fun acceptsCallAudio() = !callAudioLifetime.stopping && callAudioBroker?.isBinderAlive == true

    private val playbackAudio = ShellPlaybackAudio()
    private val splitPlaybackAudio = SplitPlaybackAudio()
    private val callDiagnostics = CallAudioDiagnostics()
    private val callIdentity: ShellCallIdentity by lazy {
        ShellCallIdentity(onRevoked = { id ->
            if (callAudio.isInitialized()) callAudio.value.revoke(id)
        }, trace = callDiagnostics::record)
    }
    private val callStateMonitor by lazy { ShellCallStateMonitor(callIdentity, callDiagnostics::record) }
    private val callAudio: Lazy<ShellCallAudio> = lazy { ShellCallAudio(callIdentity, callDiagnostics::record, callAudioLifetime) }

    override fun pollCallAudioIdentity(verify: Boolean, publishedThrough: Long): Array<String>? {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return null
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            val active = if (verify && acceptsCallAudio()) callStateMonitor.run { callIdentity.currentBridgeIdentity() } else null
            val batch = callDiagnostics.readAfter(publishedThrough)
            (listOf(active?.lease.orEmpty(), active?.retryKey.orEmpty(), batch.firstSequence.toString()) + batch.lines)
                .toTypedArray()
        }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun callAudioStatus(): String? {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return null
        val endpoint = if (callAudio.isInitialized()) callAudio.value.diagnosticStatus() else "idle"
        return "identity=${callIdentity.diagnosticStatus()} endpoint=$endpoint"
    }

    override fun callAudioOfferStatus(token: Long, offer: Long): String? {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid || !callAudio.isInitialized()) return null
        return callAudio.value.diagnosticStatus(token, offer)
    }

    override fun openCallAudio(owner: IBinder, token: Long, offer: Long, callId: String, rate: Int,
                               route: ICallAudioRoute): android.os.ParcelFileDescriptor? {
        val context = appContext ?: return null
        if (!acceptsCallAudio() || android.os.Binder.getCallingUid() != context.applicationInfo.uid) return null
        val identity = android.os.Binder.clearCallingIdentity()
        return try { callAudio.value.open(context, owner, token, offer, callId, rate, route) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun closeCallAudio(token: Long) {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return
        val identity = android.os.Binder.clearCallingIdentity()
        try { if (callAudio.isInitialized()) callAudio.value.close(token) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun revokeCallAudio(token: Long, offer: Long) {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid || !callAudio.isInitialized()) return
        val identity = android.os.Binder.clearCallingIdentity()
        try { callAudio.value.revokeOffer(token, offer) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun setCallOutputJournal(journal: ParcelFileDescriptor?, bootCount: Int): Boolean {
        val context = appContext
        if (journal == null) return false
        if (!acceptsCallAudio() || context == null || android.os.Binder.getCallingUid() != context.applicationInfo.uid || bootCount < 0) {
            runCatching { journal.close() }
            return false
        }
        return callAudio.value.setOutputJournal(context, journal, bootCount)
    }

    override fun hasCallOutputJournal(): Boolean = acceptsCallAudio() &&
        android.os.Binder.getCallingUid() == appContext?.applicationInfo?.uid &&
        callAudio.isInitialized() && callAudio.value.hasOutputJournal()
    @Volatile private var splitCaptureRequested = false
    private val bluetoothDiscovery = ShellBluetoothDiscovery()
    private val wifiSelection = ShellWifiSelection()
    override fun startWifiSelection(owner: IBinder, token: String, ssid: String, bssid: String, uid: Int, protocolFrequency: Int): String {
        if (android.os.Binder.getCallingUid() != uid || appContext?.applicationInfo?.uid != uid)
            return "ERR Wi-Fi request owner mismatch"
        val identity = android.os.Binder.clearCallingIdentity()
        return try { wifiSelection.start(owner, token, ssid, bssid, uid, protocolFrequency) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }
    override fun stopWifiSelection(token: String): String {
        val identity = android.os.Binder.clearCallingIdentity()
        return try { wifiSelection.stop(token) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun isWifiSelectionAwaitingChoice(token: String): Boolean =
        android.os.Binder.getCallingUid() == appContext?.applicationInfo?.uid && wifiSelection.isAwaitingChoice(token)

    override fun hasSavedWifiWithAutojoin(ssid: String): Boolean {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return false
        val identity = android.os.Binder.clearCallingIdentity()
        return try { runCatching { ShellCarWifi.hasSavedWifiWithAutojoin(ssid) }.getOrDefault(false) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }
    override fun startBluetoothDiscoverable(owner: IBinder, token: String, seconds: Int): String {
        val identity = android.os.Binder.clearCallingIdentity()
        return try { bluetoothDiscovery.start(appContext, owner, token, seconds) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun isWifiStationJoiningOrConnected(ssid: String): Boolean {
        if (android.os.Binder.getCallingUid() != appContext?.applicationInfo?.uid) return false
        val identity = android.os.Binder.clearCallingIdentity()
        return try { runCatching { ShellCarWifi.isWifiStationJoiningOrConnected(ssid) }.getOrDefault(false) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun stopBluetoothDiscoverable(token: String): String {
        val identity = android.os.Binder.clearCallingIdentity()
        return try { bluetoothDiscovery.stop(token) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun renewBluetoothDiscoverable(token: String): String {
        val identity = android.os.Binder.clearCallingIdentity()
        return try { bluetoothDiscovery.renew(token) }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    @Synchronized override fun startAudioCapture(owner: IBinder): android.os.ParcelFileDescriptor? {
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            splitPlaybackAudio.stop()
            splitCaptureRequested = false
            appContext?.let { playbackAudio.start(it, owner) }
        }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    @Synchronized override fun startSplitAudioCapture(owner: IBinder, navigationUid: Int): Array<android.os.ParcelFileDescriptor>? {
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            playbackAudio.stop()
            splitPlaybackAudio.stop()
            splitCaptureRequested = true
            appContext?.let { splitPlaybackAudio.start(it, owner, navigationUid) }
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    @Synchronized override fun startTimedAudioCapture(owner: IBinder, navigationUid: Int): Array<android.os.ParcelFileDescriptor>? {
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            playbackAudio.stop()
            splitPlaybackAudio.stop()
            splitCaptureRequested = navigationUid >= 0
            appContext?.let { context ->
                if (splitCaptureRequested) splitPlaybackAudio.start(context, owner, navigationUid, timedMedia = true)
                else playbackAudio.start(context, owner, timedMedia = true)?.let { arrayOf(it) }
            }
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    @Synchronized override fun startWechatSplitCapture(owner: IBinder, navigationUid: Int, wechatUid: Int,
                                                       offer: IWechatAudioOffer): Array<ParcelFileDescriptor>? {
        val context = appContext ?: return null
        if (android.os.Binder.getCallingUid() != context.applicationInfo.uid || !acceptsCallAudio() ||
            Build.VERSION.SDK_INT < 31 || Process.myUid() != 2000 || wechatUid < 10000) return null
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            if (context.packageManager.getApplicationInfo("com.tencent.mm", 0).uid != wechatUid) return null
            playbackAudio.stop()
            splitPlaybackAudio.stop()
            splitCaptureRequested = true
            splitPlaybackAudio.start(context, owner, navigationUid, timedMedia = true,
                wechat = WechatCallAudio(context, wechatUid, offer, ::acceptsCallAudio))
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    private fun wechatWindow(caller: String, answer: Boolean, guard: IWechatClickGuard?): Boolean {
        val context = appContext ?: return false
        val uid = android.os.Binder.getCallingUid()
        if (uid != context.applicationInfo.uid || uid !in 10000..99999 ||
            Process.myUid() != 2000 || !acceptsCallAudio()) return false
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            WechatVoiceWindow.inspect(caller, answer, guard)
        } finally {
            android.os.Binder.restoreCallingIdentity(identity)
        }
    }

    override fun findWechatVoiceWindow(caller: String) = wechatWindow(caller, false, null)

    override fun clickWechatVoiceButton(caller: String, answer: Boolean, guard: IWechatClickGuard) =
        wechatWindow(caller, answer, guard)

    override fun setWechatIncoming(owner: IBinder, incoming: Boolean) {
        if (acceptsCallAudio() && android.os.Binder.getCallingUid() == appContext?.applicationInfo?.uid)
            splitPlaybackAudio.setWechatIncoming(owner, incoming)
    }

    @Synchronized override fun stopAudioCapture() {
        val identity = android.os.Binder.clearCallingIdentity()
        try {
            splitPlaybackAudio.stop()
            playbackAudio.stop()
            splitCaptureRequested = false
        }
        finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun audioCaptureStatus(): String = if (splitCaptureRequested) splitPlaybackAudio.status else playbackAudio.status

    @Synchronized override fun requestPlaybackMediaRefresh(owner: IBinder, admission: IPlaybackMediaRefreshAdmission): Boolean =
        if (splitCaptureRequested) splitPlaybackAudio.requestMediaRefresh(owner, admission)
        else playbackAudio.requestMediaRefresh(owner, admission)

    // Both Shizuku constructor paths run after ActivityThread.systemMain().
    private fun packageContextForCaller(packageName: String, callerUid: Int): Context? {
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            val activityThread = Class.forName("android.app.ActivityThread")
            val thread = activityThread.getMethod("currentActivityThread").invoke(null) ?: return null
            val system = activityThread.getMethod("getSystemContext").invoke(thread) as Context
            Context::class.java.getMethod("createPackageContextAsUser", String::class.java,
                Integer.TYPE, UserHandle::class.java)
                .invoke(system, packageName, 0, UserHandle.getUserHandleForUid(callerUid)) as Context
        } catch (e: Exception) {
            Log.w(TAG, "USER-SERVICE: cannot resolve host package for uid=$callerUid", e)
            null
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    init {
        staticAppContext = appContext
        Log.i(TAG, "service init context=${appContext != null}")
        idleExecutor.scheduleWithFixedDelay({
            runCatching { retireIfIdle() }.onFailure { Log.w(TAG, "USER-SERVICE: idle check failed", it) }
        }, 10_000L, 10_000L, TimeUnit.MILLISECONDS)
    }

    /**
     * DeX 副屏走 [VirtualDisplayConfig]，把合成刷新率钉在请求值。
     * 只设编码器 KEY_FRAME_RATE 不会限制 VirtualDisplay：默认会按 120Hz 出重复帧，
     * 编码码率和发热翻倍而有效画面不变（S24+ 实测 20s 2296 帧 / 114.8fps）。
     */
    @Suppress("NewApi")
    private fun createDisplayCompat(
        dm: DisplayManager,
        name: String,
        width: Int,
        height: Int,
        dpi: Int,
        surface: Surface?,
        flags: Int,
        dexPublic: Boolean,
        refreshHz: Int,
    ): VirtualDisplay? {
        if (dexPublic && surface != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            val config = VirtualDisplayConfig.Builder(name, width, height, dpi)
                .setSurface(surface)
                .setFlags(flags)
                .setRequestedRefreshRate(refreshHz.toFloat())
                .build()
            return dm.createVirtualDisplay(config)
        }
        return dm.createVirtualDisplay(name, width, height, dpi, surface, flags)
    }

    override fun createDisplay(
        owner: IBinder,
        surface: Surface?,
        width: Int,
        height: Int,
        dpi: Int,
        flags: Int,
        name: String,
        refreshHz: Int,
    ): String {
        val ctx = appContext ?: return "ERR 没有 Context"
        // 关键：Android 17 的 DisplayManagerService 会校验 packageName 与调用 uid 的包列表。
        // UserService 的 uid 是 shell(2000)，Context 却是宿主 App 的（io.github.q1029436821.dexcar）→
        //   SecurityException: packageName must match the owner uid
        // 传 null 也会被拒（已实测）。这里把包名覆盖成 shell uid 自己登记的包名再试。
        synchronized(lock) {
            if (!displayLease.bind(owner) { callback ->
                    val death = IBinder.DeathRecipient { callback() }
                    runCatching {
                        owner.linkToDeath(death, 0)
                        val unlink: () -> Unit = { runCatching { owner.unlinkToDeath(death, 0) } }
                        unlink
                    }.getOrNull()
                }) return "ERR display owner disconnected"
            val dexPublic = flags and SpikeShell.DEX_PUBLIC_FLAG != 0
            val appFlags = flags and SpikeShell.DEX_PUBLIC_FLAG.inv()
            val base = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                (if (dexPublic) 0 else DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY)
            // 隐藏 flag（AOSP DisplayManager.java）：SUPPORTS_TOUCH=1<<6、
            // TRUSTED=1<<10、OWN_FOCUS=1<<14。OWN_FOCUS 要求 display 同时 TRUSTED。
            val touch = 1 shl 6
            val trusted = 1 shl 10
            val ownFocus = 1 shl 14
            // cardeck 2026-10-23 实测：虚拟屏必须进自己的 DisplayGroup，否则物理主屏
            // 断电/锁屏时整组跟着 OFF（车机侧表现为黑屏/冻结）。OWN_DISPLAY_GROUP 要求
            // TRUSTED（shell 已具备）；ALWAYS_UNLOCKED 另有权限，部分 ROM 不给，故三级降级。
            val ownGroup = SpikeShell.OWN_DISPLAY_GROUP_FLAG
            val alwaysUnlocked = SpikeShell.ALWAYS_UNLOCKED_DISPLAY_FLAG
            // DeX 走 OEM_MANAGED 组合：public/trusted + OWN_CONTENT_ONLY。
            // 不要 OWN_FOCUS / OWN_DISPLAY_GROUP / ALWAYS_UNLOCKED：三星把这类副屏当成
            // 普通虚拟屏，DeX 的 SecondaryLauncher 反而不会接管。
            val ownContentOnly = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
            // Android 16（One UI 8）桌面模式资格判定（WindowManagerService.isEligibleForDesktopMode）：
            //   isSystemDecorationsSupported()
            //   && isWindowingModeSupported(5)
            //   && allowContentModeSwitch()
            // allowContentModeSwitch() 要求 DisplayInfo 带 FLAG_OWN_DISPLAY_GROUP(32768)
            // 且 **不带** FLAG_SHOULD_SHOW_SYSTEM_DECORATIONS(64)、TRUSTED、非 PRIVATE；
            // 之后 WMS 会在 onDisplayInfoChangeApplied 中自动把 shouldShowSystemDecors 打开。
            // 错误地直接请求 1<<9(SHOW_SYSTEM_DECORATIONS) 反而会让 allowContentModeSwitch=false，
            // 导致三星 ShellDesktopMode 认为 "desktop not supported"，任务 deskId 全为 -1，
            // 任务栏/多任务列表被过滤成空。这里改为 OWN_DISPLAY_GROUP(1<<11)+TRUSTED。
            val candidates = if (dexPublic) {
                // scrcpy --new-display 在 One UI 8 上实测可让系统把虚拟屏当成 DeX 外接显示器：
                // 除 TRUSTED/OWN_DISPLAY_GROUP/OWN_FOCUS/ALWAYS_UNLOCKED 外，还必须同时带
                // OWN_CONTENT_ONLY + SHOULD_SHOW_SYSTEM_DECORATIONS + ROTATES_WITH_CONTENT +
                // DESTROY_CONTENT_ON_REMOVAL + SUPPORTS_TOUCH + TOUCH_FEEDBACK_DISABLED。
                // 再配合建屏前写入 force_desktop_mode_on_external_displays=1，无需
                // overlay_display_devices（不会再在手机屏幕上弹出“叠加视图”预览窗）。
                val rotatesWithContent = 1 shl 7
                val destroyContentOnRemoval = 1 shl 8
                val showSystemDecorations = 1 shl 9
                val alwaysUnlockedFlag = 1 shl 12
                val touchFeedbackDisabled = 1 shl 13
                val dexBase = DisplayManager.VIRTUAL_DISPLAY_FLAG_PUBLIC or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION or
                    DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
                val scrcpyLike = dexBase or touch or rotatesWithContent or destroyContentOnRemoval or
                    showSystemDecorations or trusted or ownGroup or alwaysUnlockedFlag or
                    touchFeedbackDisabled or ownFocus
                intArrayOf(
                    scrcpyLike,
                    scrcpyLike and ownFocus.inv(),
                    scrcpyLike and touchFeedbackDisabled.inv(),
                    scrcpyLike and alwaysUnlockedFlag.inv(),
                    scrcpyLike and ownFocus.inv() and touchFeedbackDisabled.inv() and alwaysUnlockedFlag.inv(),
                    base or touch or trusted or ownGroup,
                    base or trusted or ownGroup,
                    base or ownContentOnly or touch or trusted or ownGroup,
                    base or ownContentOnly or trusted or ownGroup,
                    base or touch or trusted or ownGroup or ownContentOnly,
                    base or touch or trusted,
                    base or ownContentOnly or touch or trusted,
                    base or touch,
                    base,
                )
            } else {
                intArrayOf(
                    base or appFlags or touch or ownFocus or trusted or ownGroup or alwaysUnlocked,
                    base or appFlags or touch or ownFocus or trusted or ownGroup,
                    base or appFlags or touch or ownFocus or trusted,
                    base or appFlags or touch or ownFocus,
                    base or appFlags or touch,
                    base or appFlags,
                )
            }

            var lastError: Throwable? = null
            var lastLabel = ""
            val failedCandidates = mutableListOf<String>()
            for (pkg in listOf("com.android.shell", "android")) {
                val dm = runCatching {
                    val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
                    ctor.isAccessible = true
                    ctor.newInstance(PackageOverrideContext(ctx, pkg)) as DisplayManager
                }.getOrElse {
                    SpikeReport.add("SHELL", "构造 DisplayManager(pkg=$pkg) 失败: ${it.message}")
                    failedCandidates += "$pkg/manager=${it.javaClass.simpleName}:${it.message.orEmpty().lineSequence().firstOrNull().orEmpty().take(160)}"
                    null
                } ?: continue
                SpikeReport.add("SHELL", "尝试 package=$pkg（真实 uid=${android.os.Process.myUid()}）")
                for (candidate in candidates) {
                    try {
                        val vd = createDisplayCompat(dm, name, width, height, dpi, surface, candidate, dexPublic, refreshHz)
                        if (vd != null) {
                            display = vd
                            displays[vd.display.displayId] = vd
                            displaySizes[vd.display.displayId] = Triple(width, height, dpi)
                            displayCreationFlags[vd.display.displayId] = candidate
                            // Trusted secondary displays still default to FALLBACK_DISPLAY on some ROMs.
                            // Set this before launching any activity so search keyboards join the encoded display.
                            val flagsGranted = runCatching { vd.display.flags }.getOrNull()
                            val ime = ShellDisplayWindow.configureIme(vd.display, flagsGranted)
                            val grantedFlags = flagsGranted?.let { "0x${it.toString(16)}" } ?: "unknown"
                            val failures = failedCandidates.joinToString(" | ").ifEmpty { "none" }
                            val msg = "OK id=${vd.display.displayId} flags=0x${candidate.toString(16)} package=$pkg " +
                                "refresh=${if (dexPublic) "${refreshHz}Hz" else "default"} ime=$ime " +
                                "grantedDisplayFlags=$grantedFlags rejected=[$failures]"
                            Log.i(TAG, "createDisplay $msg")
                            SpikeReport.add("SHELL", "createDisplay $msg")
                            return msg
                        }
                        Log.w(TAG, "createDisplay(pkg=$pkg) 返回 null，flags=0x${candidate.toString(16)}")
                        failedCandidates += "$pkg/0x${candidate.toString(16)}=null"
                    } catch (t: Throwable) {
                        lastError = t
                        lastLabel = "pkg=$pkg flags=0x${candidate.toString(16)}"
                        failedCandidates += "$pkg/0x${candidate.toString(16)}=${t.javaClass.simpleName}:${t.message.orEmpty().lineSequence().firstOrNull().orEmpty().take(160)}"
                        Log.w(TAG, "createDisplay $lastLabel 失败: $t")
                    }
                }
            }
            val stack = lastError?.stackTraceToString()?.take(1200).orEmpty()
            return "ERR 全部失败（$lastLabel）: ${lastError?.javaClass?.name}: ${lastError?.message}\n$stack\n" +
                "rejected=[${failedCandidates.joinToString(" | ")}]"
        }
    }

    override fun createOverlayMirrorDisplay(
        owner: IBinder,
        surface: Surface?,
        width: Int,
        height: Int,
        dpi: Int,
        name: String,
        refreshHz: Int,
    ): String {
        val ctx = appContext ?: return "ERR 没有 Context"
        if (surface == null || !surface.isValid) return "ERR surface 无效"
        synchronized(lock) {
            if (!displayLease.bind(owner) { callback ->
                    val death = IBinder.DeathRecipient { callback() }
                    runCatching {
                        owner.linkToDeath(death, 0)
                        val unlink: () -> Unit = { runCatching { owner.unlinkToDeath(death, 0) } }
                        unlink
                    }.getOrNull()
                }) return "ERR display owner disconnected"

            fun overlayDisplays(dm: DisplayManager): List<Display> = dm.displays.filter { d ->
                val uniqueId = runCatching {
                    d.javaClass.getMethod("getUniqueId").invoke(d) as? String
                }.getOrNull()
                uniqueId?.startsWith("overlay:") == true
            }

            val dm = runCatching {
                val ctor = DisplayManager::class.java.getDeclaredConstructor(Context::class.java)
                ctor.isAccessible = true
                ctor.newInstance(PackageOverrideContext(ctx, "com.android.shell")) as DisplayManager
            }.getOrElse {
                Log.w(TAG, "overlay: construct DisplayManager failed: $it")
                ctx.getSystemService(DisplayManager::class.java)
            } ?: return "ERR DisplayManager 不可用"

            val setting = "${width}x${height}/${dpi}"
            // 上一次会话异常退出时，旧 overlay 屏上可能还留着从手机主屏迁来、沿用手机密度的任务；
            // 移除旧 overlay 屏会让系统把它们搬回手机主屏并保持损坏布局（微信只剩标题栏/放大画面）。
            // 因此清掉旧 setting 之前先把这类任务 force-stop，让手机侧下次冷启动恢复。
            runCatching {
                val stale = overlayDisplays(dm)
                if (stale.isNotEmpty()) {
                    val dpiById = HashMap<Int, Int>(stale.size)
                    for (d in stale) {
                        val metrics = DisplayMetrics()
                        runCatching { d.getRealMetrics(metrics); dpiById[d.displayId] = metrics.densityDpi }
                    }
                    if (dpiById.isNotEmpty()) cleanupStaleOverlayTasksLocked(dpiById)
                }
            }.onFailure { Log.w(TAG, "overlay: cleanup stale tasks failed: $it") }
            // Remove any stale overlay (from a previous session or dev options) first, so we
            // always mirror the display we just created.
            val cleared = writeOverlaySetting(ctx, null)
            if (cleared.startsWith("ERR")) Log.w(TAG, "overlay: clear old setting failed: $cleared")
            var waited = 0
            while (overlayDisplays(dm).isNotEmpty() && waited < 2500) {
                SystemClock.sleep(100)
                waited += 100
            }
            val oldIds = overlayDisplays(dm).map { it.displayId }

            val written = writeOverlaySetting(ctx, setting)
            if (written.startsWith("ERR")) {
                Log.w(TAG, "overlay: put setting failed: $written")
                return "ERR 写 overlay_display_devices 失败: $written"
            }
            val before = oldIds.toSet()
            var overlay: Display? = null
            waited = 0
            while (waited < 5000) {
                overlay = overlayDisplays(dm).firstOrNull { it.displayId !in before }
                if (overlay != null) break
                SystemClock.sleep(100)
                waited += 100
            }
            val target = overlay ?: run {
                writeOverlaySetting(ctx, null)
                return "ERR overlay display 未出现（setting=$setting）"
            }
            val overlayId = target.displayId
            val mirror = try {
                // Same call scrcpy uses: static hidden @SystemApi DisplayManager.createVirtualDisplay(
                // name, width, height, displayIdToMirror, surface). It builds an AUTO_MIRROR
                // virtual display whose frames come from displayIdToMirror and land in surface.
                val method = DisplayManager::class.java.getMethod(
                    "createVirtualDisplay",
                    String::class.java,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Int::class.javaPrimitiveType,
                    Surface::class.java,
                )
                method.invoke(null, name, width, height, overlayId, surface) as? VirtualDisplay
            } catch (t: Throwable) {
                Log.w(TAG, "overlay: create mirror failed", t)
                writeOverlaySetting(ctx, null)
                return "ERR mirror 创建失败: ${(t.cause ?: t).javaClass.simpleName}: ${(t.cause ?: t).message}"
            } ?: run {
                writeOverlaySetting(ctx, null)
                return "ERR mirror 返回 null"
            }
            displays[overlayId] = mirror
            overlayMirrors[overlayId] = mirror
            displaySizes[overlayId] = Triple(width, height, dpi)
            displayCreationFlags[overlayId] = SpikeShell.DEX_PUBLIC_FLAG
            val msg = "OK id=$overlayId flags=0x${SpikeShell.DEX_PUBLIC_FLAG.toString(16)} package=com.android.shell " +
                "overlay=$setting mirrorDisplay=${runCatching { mirror.display.displayId }.getOrDefault(-1)} " +
                "name=${runCatching { target.name }.getOrDefault("?")}"
            Log.i(TAG, "createOverlayMirrorDisplay $msg")
            SpikeReport.add("SHELL", "createOverlayMirrorDisplay $msg")
            return msg
        }
    }

    override fun showLockTaskbar(displayId: Int, heightPx: Int): String {
        val context = appContext ?: return "ERR no_context"
        val h = heightPx.coerceIn(36, 160)
        synchronized(lockTaskbarLock) {
            val existing = lockTaskbar
            if (existing != null && lockTaskbarDisplayId == displayId && lockTaskbarHeightPx == h) {
                return "OK display=$displayId height=$h reused"
            }
            existing?.dismiss()
            val next = ShellLockTaskbar(context, displayId, h)
            val result = next.show()
            if (result.startsWith("OK")) {
                lockTaskbar = next
                lockTaskbarDisplayId = displayId
                lockTaskbarHeightPx = h
            } else {
                next.dismiss()
                lockTaskbar = null
                lockTaskbarDisplayId = -1
                lockTaskbarHeightPx = -1
            }
            Log.i(TAG, "showLockTaskbar display=$displayId height=$h result=$result")
            return result
        }
    }

    override fun updateLockTaskbar(
        displayId: Int,
        packages: Array<String>?,
        labels: Array<String>?,
        activePackage: String?,
    ): String {
        val bar = lockTaskbar
        if (bar == null || lockTaskbarDisplayId != displayId) return "ERR not_shown"
        bar.update(
            packages ?: emptyArray(),
            labels ?: emptyArray(),
            activePackage,
        )
        return "OK"
    }

    override fun ensureOverlayPermission(packageName: String): String {
        if (packageName.isBlank()) return "ERR empty package"
        val commands = arrayOf(
            arrayOf("appops", "set", packageName, "SYSTEM_ALERT_WINDOW", "allow"),
            arrayOf("cmd", "appops", "set", packageName, "SYSTEM_ALERT_WINDOW", "allow"),
        )
        var last = "ERR appops"
        for (cmd in commands) {
            val result = runCatching {
                val process = Runtime.getRuntime().exec(cmd)
                // 并发排空两路输出，避免管道写满阻塞；子进程卡死时也能按 4 秒超时返回。
                val outRef = java.util.concurrent.atomic.AtomicReference("")
                val errRef = java.util.concurrent.atomic.AtomicReference("")
                fun drain(stream: java.io.InputStream, target: java.util.concurrent.atomic.AtomicReference<String>): Thread =
                    Thread {
                        target.set(runCatching { stream.bufferedReader().use { it.readText() } }.getOrDefault(""))
                    }.apply { isDaemon = true; start() }
                val outThread = drain(process.inputStream, outRef)
                val errThread = drain(process.errorStream, errRef)
                val done = process.waitFor(4, TimeUnit.SECONDS)
                if (!done) {
                    process.destroy()
                    runCatching { outThread.join(200) }
                    runCatching { errThread.join(200) }
                    "ERR appops timeout"
                } else {
                    runCatching { outThread.join(1_000) }
                    runCatching { errThread.join(1_000) }
                    val out = outRef.get().trim()
                    val err = errRef.get().trim()
                    if (process.exitValue() == 0) "OK appops allow"
                    else "ERR appops exit=${process.exitValue()} ${(err.ifEmpty { out }).take(120)}"
                }
            }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }
            if (result.startsWith("OK")) {
                Log.i(TAG, "ensureOverlayPermission $packageName result=$result via=${cmd.joinToString(" ")}")
                return result
            }
            last = result
        }
        Log.w(TAG, "ensureOverlayPermission $packageName failed: $last")
        return last
    }

    override fun hideLockTaskbar(): String = synchronized(lockTaskbarLock) {
        val bar = lockTaskbar
        lockTaskbar = null
        lockTaskbarDisplayId = -1
        lockTaskbarHeightPx = -1
        bar?.dismiss()
        "OK"
    }

    override fun flashLockTaskbar(x: Int): String {
        val bar = lockTaskbar ?: return "ERR not_shown"
        bar.flash(x)
        return "OK"
    }

    override fun releaseDisplay(): String = synchronized(lock) {
        val had = displays.size
        runCatching { hideLockTaskbar() }
        releaseDisplaysLocked()
        if (physicalScreenOff) {
            runCatching { setPhysicalScreenPower(true) }
        }
        "OK released=$had"
    }

    override fun restoreProjectionDisplayPower(owner: IBinder, displayId: Int): String = synchronized(lock) {
        // Keep release and surface detachment serialized with the per-display request.
        if (displayId <= 0 || !owner.isBinderAlive || !displayLease.owns(owner)) return@synchronized "stale"
        val vd = displays[displayId] ?: return@synchronized "missing"
        runCatching {
            val target = vd.display
            if (!target.isValid || target.displayId != displayId || vd.surface?.isValid != true ||
                (target.name != "dexcar-d1" && !target.name.startsWith("dexcar-map-"))) return@synchronized "inactive"
            if (target.state == Display.STATE_ON) return@synchronized "already_changed"
            val previousState = target.state
            // This is deliberately display-scoped. Never use a device wake or a global power fallback.
            val api = Class.forName("android.hardware.display.DisplayManagerGlobal")
            val instance = api.getMethod("getInstance").invoke(null)
            val identity = android.os.Binder.clearCallingIdentity()
            val result = try {
                api.getMethod("requestDisplayPower", Integer.TYPE, Integer.TYPE)
                    .invoke(instance, displayId, Display.STATE_ON)
            } finally {
                android.os.Binder.restoreCallingIdentity(identity)
            }
            "accepted=$result previousState=$previousState"
        }.getOrElse { "failed=${(it.cause ?: it).javaClass.simpleName}" }
    }

    override fun updateDisplaySurface(displayId: Int, surface: Surface?, width: Int, height: Int, dpi: Int): String = synchronized(lock) {
        val vd = displays[displayId] ?: return@synchronized "ERR display=$displayId missing"
        runCatching {
            val size = Triple(width, height, dpi)
            if (width > 0 && height > 0 && dpi > 0 && displaySizes[displayId] != size) {
                vd.resize(width, height, dpi)
                displaySizes[displayId] = size
            }
            vd.surface = surface
            // A resized or reused map display can return to the ROM's default keyboard policy.
            val ime = if (surface != null && vd.display.name.startsWith("dexcar-map-")) {
                val grantedFlags = runCatching { vd.display.flags }.getOrNull()
                " ime=${ShellDisplayWindow.configureIme(vd.display, grantedFlags, checkFirst = true)}"
            } else ""
            "OK display=$displayId ${width}x$height surface=${surface != null}$ime"
        }.getOrElse { "ERR ${it.message}" }
    }

    override fun releaseDisplayById(displayId: Int): String = synchronized(lock) {
        val vd = displays[displayId]
        try {
            vd?.release()
        } catch (e: RuntimeException) {
            return@synchronized "ERR display=$displayId release=${e.javaClass.simpleName}"
        }
        displays.remove(displayId)
        if (lockTaskbarDisplayId == displayId) runCatching { hideLockTaskbar() }
        if (overlayMirrors.remove(displayId) != null && overlayMirrors.isEmpty()) {
            clearOverlayDisplaySetting()
        }
        displaySizes.remove(displayId)
        displayCreationFlags.remove(displayId)
        mapTouches.remove(displayId)
        mouseHoveringDisplays.remove(displayId)
        if (display === vd) display = displays.values.lastOrNull()
        "OK released=${vd != null} remaining=${displays.size}"
    }

    override fun closeMediaCardDisplay(displayId: Int): String = synchronized(lock) {
        val owned = displays[displayId] ?: return@synchronized "OK released=false"
        if (owned.display.name != SpikeShell.MEDIA_CARD_DISPLAY_NAME) return@synchronized "ERR not a media display"
        val mode = ShellDisplayWindow.destroyContentOnRemoval(displayId)
        if (mode != "destroy") return@synchronized "UNSUPPORTED contentOnRemoval=$mode"
        "${releaseDisplayById(displayId)} contentOnRemoval=$mode"
    }

    override fun prepareProjection(retainedMapName: String): String = synchronized(lock) {
        val retained = displays.entries.lastOrNull {
            retainedMapName.isNotEmpty() && it.value.display.isValid && it.value.display.name == retainedMapName
        }?.key
        // The card owner restores task/window state before releasing its display.
        val retired = displays.filter { (id, display) ->
            id != retained && display.display.name != SpikeShell.MEDIA_CARD_DISPLAY_NAME
        }.keys
        retired.forEach { releaseDisplayById(it) }
        if (retained == null) return@synchronized "OK id=-1"
        val vd = displays.getValue(retained)
        // No resize or activity relaunch: navigation and the manually selected camera survive.
        vd.surface = null
        val size = displaySizes.getValue(retained)
        "OK id=$retained width=${size.first} height=${size.second} dpi=${size.third}"
    }

    // ---- 物理主屏电源（真息屏；系统保持唤醒，虚拟屏继续渲染） ----

    /**
     * 对物理主屏做硬件级断电/点亮（scrcpy `-S/--turn-screen-off` 同款）：
     * 不按电源键（那会锁屏 + Doze），只切断面板电源。框架仍认为亮屏，
     * 独立显示组的虚拟屏继续 60fps，Keyguard 也不会画到它上面。
     */
    override fun setPhysicalScreenPower(on: Boolean): Boolean {
        val token = internalDisplayToken()
        if (token == null) {
            SpikeReport.add("SHELL", "setPhysicalScreenPower($on) 失败：拿不到物理屏 token")
            Log.w(TAG, "setPhysicalScreenPower($on): no physical display token")
            return false
        }
        val ok = setDisplayPowerMode(token, if (on) POWER_MODE_NORMAL else POWER_MODE_OFF)
        if (ok) physicalScreenOff = !on
        SpikeReport.add("SHELL", "setPhysicalScreenPower($on) ok=$ok")
        Log.i(TAG, "setPhysicalScreenPower($on) ok=$ok")
        return ok
    }

    private fun setDisplayPowerMode(token: IBinder, mode: Int): Boolean = try {
        Class.forName("android.view.SurfaceControl")
            .getMethod("setDisplayPowerMode", IBinder::class.java, Integer.TYPE)
            .invoke(null, token, mode)
        true
    } catch (t: Throwable) {
        Log.w(TAG, "SurfaceControl.setDisplayPowerMode($mode) 失败: $t")
        false
    }

    /**
     * 物理主屏 token。Android 14（SDK 34）删除了 SurfaceControl.getInternalDisplayToken /
     * getPhysicalDisplayToken，只剩 services.jar 里的 DisplayControl——必须用
     * ClassLoaderFactory + SYSTEMSERVERCLASSPATH 造类加载器并注册 libandroid_servers.so
     * （scrcpy / cardeck 同款）。
     */
    private fun internalDisplayToken(): IBinder? {
        if (Build.VERSION.SDK_INT >= 34) {
            displayControlClass?.let { cls ->
                try {
                    val ids = cls.getMethod("getPhysicalDisplayIds").invoke(null) as LongArray
                    if (ids.isNotEmpty()) {
                        return cls
                            .getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType!!)
                            .invoke(null, ids[0]) as? IBinder
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "DisplayControl 取 token 失败: $t")
                }
            }
        }
        try {
            val sc = Class.forName("android.view.SurfaceControl")
            val token = runCatching { sc.getMethod("getInternalDisplayToken").invoke(null) }
                .getOrElse {
                    val ids = sc.getMethod("getPhysicalDisplayIds").invoke(null) as LongArray
                    sc.getMethod("getPhysicalDisplayToken", Long::class.javaPrimitiveType!!)
                        .invoke(null, ids[0])
                }
            return token as? IBinder
        } catch (t: Throwable) {
            Log.w(TAG, "SurfaceControl 取 token 失败: $t")
        }
        return null
    }

    private val displayControlClass: Class<*>? by lazy {
        try {
            val factory = Class.forName("com.android.internal.os.ClassLoaderFactory")
            val create = factory.getDeclaredMethod(
                "createClassLoader",
                String::class.java,
                String::class.java,
                String::class.java,
                ClassLoader::class.java,
                Integer.TYPE,
                java.lang.Boolean.TYPE,
                String::class.java,
            )
            val classpath = System.getenv("SYSTEMSERVERCLASSPATH")
            if (classpath.isNullOrEmpty()) {
                Log.w(TAG, "SYSTEMSERVERCLASSPATH 为空——无法加载 DisplayControl")
                return@lazy null
            }
            val loader = create.invoke(
                null,
                classpath,
                null,
                null,
                ClassLoader.getSystemClassLoader(),
                0,
                true,
                null,
            ) as ClassLoader
            val cls = loader.loadClass("com.android.server.display.DisplayControl")
            registerAndroidServersLibrary(cls)
            Log.i(TAG, "DisplayControl 已就绪")
            cls
        } catch (t: Throwable) {
            Log.w(TAG, "DisplayControl 加载失败（SDK ${Build.VERSION.SDK_INT}）: $t")
            null
        }
    }

    @SuppressLint("BlockedPrivateApi")
    private fun registerAndroidServersLibrary(cls: Class<*>) {
        val loadLibrary0 =
            Runtime::class.java.getDeclaredMethod("loadLibrary0", Class::class.java, String::class.java)
        loadLibrary0.isAccessible = true
        loadLibrary0.invoke(Runtime.getRuntime(), cls, "android_servers")
    }

    override fun status(): String = synchronized(lock) {
        val vd = display ?: return "OK no display"
        val displayId = vd.display.displayId
        val state = runCatching { vd.display.state }.getOrDefault(-1)
        val details = displays.entries.joinToString(" | ") { (id, virtualDisplay) ->
            val displayFlags = runCatching { "0x${virtualDisplay.display.flags.toString(16)}" }.getOrDefault("unknown")
            "$id:creationFlags=0x${displayCreationFlags.getValue(id).toString(16)},displayFlags=$displayFlags"
        }
        "OK id=$displayId state=$state flags=0x${displayCreationFlags.getValue(displayId).toString(16)} " +
            "count=${displays.size} displays=[$details]"
    }

    // ------------------------------------------------------------ 触摸注入（shell 身份）

    private var inputManager: Any? = null
    private var injectMethod: Method? = null
    private var setDisplayIdMethod: Method? = null
    private var inputError: String = "未初始化"

    override fun readDisplayImePolicy(displayId: Int): String = ShellDisplayWindow.readIme(displayId)

    override fun observeCarWithMap() = observeNativeMap(io.github.q1029436821.dexcar.session.CarWithSourceProvider.Xiaomi.packageName)
    override fun observeCarPlusMap() = observeNativeMap(io.github.q1029436821.dexcar.session.CarWithSourceProvider.Oppo.packageName)

    override fun observeSystemCarLifeMap(ownerPackage: String): Array<String>? =
        if (ownerPackage in io.github.q1029436821.dexcar.session.StartupRequirements.SYSTEM_MAP_PACKAGES) observeNativeMap(ownerPackage) else null

    private fun observeNativeMap(owner: String): Array<String>? {
        val ctx = appContext ?: return null
        if (android.os.Binder.getCallingUid() != ctx.applicationInfo.uid ||
            android.os.Process.myUid() !in listOf(0, 2000)) return null
        val token = android.os.Binder.clearCallingIdentity()
        return try { ShellCarWithMap.observe(ctx, owner) } catch (_: Exception) { null }
        catch (_: LinkageError) { null }
        finally { android.os.Binder.restoreCallingIdentity(token) }
    }

    override fun captureCarWithMap(owner: IBinder, identity: Array<String>?, areaWidth: Int,
                                    areaHeight: Int, fillBackground: Boolean, cropLeft: Int,
                                    pixels: android.os.SharedMemory?): IntArray? {
        if (pixels == null) return null
        return pixels.use { memory ->
            val ctx = appContext ?: return null
            val source = io.github.q1029436821.dexcar.core.CarWithMapIdentity.parse(identity) ?: return null
            if (android.os.Binder.getCallingUid() != ctx.applicationInfo.uid ||
                android.os.Process.myUid() !in listOf(0, 2000)) return null
            val token = android.os.Binder.clearCallingIdentity()
            try {
                ShellInstrumentMap.capture(ctx, source.id, source.width, source.height, areaWidth, areaHeight,
                    fillBackground, cropLeft, memory,
                    source = source) {
                    owner.isBinderAlive && ShellCarWithMap.matches(ctx, source)
                }
            } catch (_: Exception) { null }
            catch (_: LinkageError) { null }
            finally { android.os.Binder.restoreCallingIdentity(token) }
        }
    }

    override fun captureInstrumentMap(owner: IBinder, displayId: Int, width: Int, height: Int,
                                      areaWidth: Int, areaHeight: Int, fillBackground: Boolean, cropLeft: Int,
                                      pixels: android.os.SharedMemory?): IntArray? {
        if (pixels == null) return null
        return pixels.use { memory ->
            val ctx = appContext ?: return null
            val serviceUid = android.os.Process.myUid()
            if ((serviceUid != 2000 && serviceUid != 0) || ctx.packageName != io.github.q1029436821.dexcar.BuildConfig.APPLICATION_ID ||
                android.os.Binder.getCallingUid() != ctx.applicationInfo.uid || displayId <= 0) return null
            val identity = android.os.Binder.clearCallingIdentity()
            try {
                val (vd, surface) = synchronized(lock) {
                    val vd = displays[displayId] ?: return null
                    vd to (vd.surface ?: return null)
                }
                ShellInstrumentMap.capture(ctx, displayId, width, height, areaWidth, areaHeight, fillBackground, cropLeft, memory) {
                    synchronized(lock) {
                        val size = displaySizes[displayId]
                        val actual = android.graphics.Point()
                        vd.display.getRealSize(actual)
                        owner.isBinderAlive && displayLease.owns(owner) && displays[displayId] === vd &&
                            vd.display.isValid && vd.display.name == "dexcar-map-amap" && vd.surface === surface &&
                            surface.isValid && size?.first == width && size.second == height &&
                            actual.x == width && actual.y == height
                    }
                }
            } catch (_: Exception) { null }
            catch (_: LinkageError) { null }
            finally { android.os.Binder.restoreCallingIdentity(identity) }
        }
    }

    override fun inputState(): String {
        val ok = ensureInput()
        return if (ok) "OK inject=${injectMethod != null} displayId=${setDisplayIdMethod != null}"
        else "ERR $inputError"
    }

    override fun motion(
        displayId: Int,
        action: Int,
        x: Int,
        y: Int,
        downTimeMs: Long,
    ): String {
        if (!ensureInput()) return "ERR $inputError"
        val a = when (action) {
            0 -> MotionEvent.ACTION_DOWN
            1 -> MotionEvent.ACTION_UP
            2 -> MotionEvent.ACTION_MOVE
            else -> MotionEvent.ACTION_CANCEL
        }
        val now = SystemClock.uptimeMillis()
        val dt = if (downTimeMs > 0L) downTimeMs else now
        val ev = MotionEvent.obtain(
            dt,
            now,
            a,
            x.toFloat(),
            y.toFloat(),
            1f,
            1f,
            0,
            1f,
            1f,
            0,
            0,
        )
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        val ok = sendAsync(displayId, ev)
        return if (ok) "OK" else "ERR $inputError"
    }

    override fun touchEvent(displayId: Int, event: MotionEvent): String = injectTouchEvent(displayId, event)


    /**
     * 三星 DeX 的桌面右键：先用鼠标 hover 定位，再注入 secondary button 的 down/up。
     * 车机触摸没有右键，长按由 CarUiCaster 转换到这里。
     */
    override fun secondaryClick(displayId: Int, x: Int, y: Int): String =
        mouseGesture(displayId, x, y, MotionEvent.BUTTON_SECONDARY, holdMs = 250)

    override fun mouseClick(displayId: Int, x: Int, y: Int): String =
        // 任务栏/桌面点击的合手时间不需要 120ms：40ms 已足够让 Launcher 识别为单击，
        // 更短意味着车机上点任务栏几乎立即响应（每次点击晚 120ms 是用户能明显感知的延迟）。
        mouseGesture(displayId, x, y, MotionEvent.BUTTON_PRIMARY, holdMs = 40)

    /** 鼠标左键拖放：DeX 桌面小组件列表只接受鼠标按住拖动，触摸长按会被忽略。 */
    override fun mouseDrag(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String {
        if (displayId <= 0 || !displays.containsKey(displayId)) return "ERR display missing"
        if (!ensureInput()) return "ERR $inputError"
        val hover = synchronized(lock) { injectMouseHover(displayId, x1, y1) }
        if (!hover.ok) return MouseHoverSequence.reply(hover, inputError)
        val downTime = SystemClock.uptimeMillis()
        fun setActionButton(ev: MotionEvent, button: Int): String? = runCatching {
            MotionEvent::class.java.getMethod("setActionButton", Int::class.javaPrimitiveType).invoke(ev, button)
            null
        }.getOrElse { it.message ?: "setActionButton failed" }
        fun sendMouse(action: Int, x: Int, y: Int, buttons: Int, actionButton: Int? = null): String? {
            val ev = mouseEvent(x, y, downTime, action, buttons)
            if (actionButton != null) {
                val err = setActionButton(ev, actionButton)
                if (err != null) {
                    ev.recycle()
                    return err
                }
            }
            return if (sendAsync(displayId, ev)) null else inputError.ifBlank { "inject failed" }
        }
        var error: String? = synchronized(lock) {
            sendMouse(MotionEvent.ACTION_DOWN, x1, y1, MotionEvent.BUTTON_PRIMARY)
                ?: sendMouse(MotionEvent.ACTION_BUTTON_PRESS, x1, y1, MotionEvent.BUTTON_PRIMARY, MotionEvent.BUTTON_PRIMARY)
        }
        if (error == null) {
            // Launcher 小组件选择器先要按住约 300ms 进入拖拽，再移动；立刻移动会被当成普通滑动。
            SystemClock.sleep(400)
            val steps = (durationMs.coerceIn(100, 5000) / 20).coerceIn(4, 120)
            for (i in 1..steps) {
                val f = i.toFloat() / steps
                val x = kotlin.math.round(x1 + (x2 - x1) * f).toInt()
                val y = kotlin.math.round(y1 + (y2 - y1) * f).toInt()
                val moveErr = synchronized(lock) {
                    sendMouse(MotionEvent.ACTION_MOVE, x, y, MotionEvent.BUTTON_PRIMARY)
                }
                if (moveErr != null) {
                    error = moveErr
                    break
                }
                SystemClock.sleep(16)
            }
        }
        val endError = synchronized(lock) {
            if (error == null) {
                sendMouse(MotionEvent.ACTION_BUTTON_RELEASE, x2, y2, 0, MotionEvent.BUTTON_PRIMARY)
                    ?: sendMouse(MotionEvent.ACTION_UP, x2, y2, 0)
            } else {
                sendMouse(MotionEvent.ACTION_UP, x2, y2, 0)
                error
            }
        }
        return if (endError == null) "OK" else "ERR $endError"
    }

    /**
     * 普通 App 进程在 Android 14+ 调 WallpaperManager.getWallpaperFile 会直接
     * SecurityException（没有 READ_WALLPAPER_INTERNAL）。本服务运行在 shell UID，
     * com.android.shell 自带 READ_WALLPAPER_INTERNAL，所以由这里打开壁纸文件并把
     * ParcelFileDescriptor 传回 App；调用方负责 decode 和关闭。
     */
    @SuppressLint("MissingPermission") // 本服务在 shell UID 下运行，com.android.shell 自带 READ_WALLPAPER_INTERNAL。
    override fun openWallpaper(which: Int): ParcelFileDescriptor? {
        val context = appContext ?: return null
        return runCatching {
            WallpaperManager.getInstance(context).getWallpaperFile(which)
        }.onFailure {
            Log.w(TAG, "openWallpaper which=$which 失败: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrNull()
    }

    override fun wallpaperId(which: Int): Int {
        val context = appContext ?: return -1
        return runCatching {
            WallpaperManager.getInstance(context).getWallpaperId(which)
        }.onFailure {
            Log.w(TAG, "wallpaperId which=$which 失败: ${it.javaClass.simpleName}: ${it.message}")
        }.getOrDefault(-1)
    }

    /**
     * 右键分阶段第一步：只做 hover 定位。
     * 原来的 secondaryClick() 把 hover 和 250ms 等待、按键打包在一次不可中断的调用里，
     * 手势在等待期间失效也停不下来。拆开之后等待由调用方（可取消的协程）掌握。
     */
    override fun mouseHover(displayId: Int, x: Int, y: Int): String = synchronized(lock) {
        if (displayId <= 0 || !displays.containsKey(displayId)) return@synchronized "ERR display missing"
        if (!ensureInput()) return@synchronized "ERR $inputError"
        // hover 定位失败必须回非 "OK"：控制器会放弃右键，不再把失败当成功继续按键。
        val outcome = injectMouseHover(displayId, x, y)
        MouseHoverSequence.reply(outcome, inputError)
    }

    /** 右键分阶段第二步：在已 hover 位置立即按下/抬起右键。 */
    override fun secondaryClickButton(displayId: Int, x: Int, y: Int): String = synchronized(lock) {
        if (displayId <= 0 || !displays.containsKey(displayId)) return@synchronized "ERR display missing"
        if (!ensureInput()) return@synchronized "ERR $inputError"
        injectMouseButton(displayId, x, y, MotionEvent.BUTTON_SECONDARY)
    }

    /**
     * DeX 桌面、任务栏这类 Launcher 窗口会忽略注入的“触摸”事件（触摸长按点桌面没反应），
     * 但对注入的鼠标事件是接受的：左键单击能点开图标/任务栏按钮，右键能弹桌面菜单。
     * 所以车机上的点击在桌面区/任务栏区统一翻译成鼠标点击。
     */
    private fun mouseGesture(displayId: Int, x: Int, y: Int, button: Int, holdMs: Long): String {
        // 关键：按住时长这段时间绝不能占着全局 input 锁。旧实现 synchronized 里 sleep(120)，
        // 期间所有触摸注入（injectTouchEvent 也走同一把锁）都要排队，表现为整个桌面触摸发粘。
        // 现在 hover 与 button 各用一次短锁，等待放在两段之间。
        val hover = synchronized(lock) {
            if (displayId <= 0 || !displays.containsKey(displayId)) return "ERR display missing"
            if (!ensureInput()) return "ERR $inputError"
            injectMouseHover(displayId, x, y)
        }
        if (!hover.ok) return MouseHoverSequence.reply(hover, inputError)
        if (holdMs > 0) SystemClock.sleep(holdMs)
        return synchronized(lock) {
            if (displayId <= 0 || !displays.containsKey(displayId)) return@synchronized "ERR display missing"
            if (!ensureInput()) return@synchronized "ERR $inputError"
            injectMouseButton(displayId, x, y, button)
        }
    }

    private fun mouseEvent(
        x: Int,
        y: Int,
        downTime: Long,
        action: Int,
        buttons: Int,
    ): MotionEvent {
        val props = arrayOf(MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_MOUSE
        })
        val coords = arrayOf(MotionEvent.PointerCoords().apply {
            this.x = x.toFloat()
            this.y = y.toFloat()
            pressure = 1f
            size = 1f
        })
        return MotionEvent.obtain(
            downTime, SystemClock.uptimeMillis(), action, 1, props, coords,
            0, buttons, 1f, 1f, 0, 0, InputDevice.SOURCE_MOUSE, 0,
        )
    }

    /**
     * 按 InputDispatcher 的 hover 状态机注入指针定位：
     * 同一 display 上首次 ENTER + MOVE，已处于 hovering 时只发 MOVE（重复 ENTER 会被系统整帧拒绝），
     * 状态不一致时由 MouseHoverSequence 用 EXIT 复位后重试一轮。
     * 任一必需帧失败（或抛异常）返回 false。调用方持 lock。
     */
    private fun injectMouseHover(displayId: Int, x: Int, y: Int): MouseHoverSequence.Outcome {
        val downTime = SystemClock.uptimeMillis()
        fun send(action: Int): Boolean = runCatching {
            sendAsync(displayId, mouseEvent(x, y, downTime, action, 0))
        }.getOrDefault(false)
        val outcome = MouseHoverSequence.inject(
            alreadyHovering = mouseHoveringDisplays.contains(displayId),
            sendEnter = { send(MotionEvent.ACTION_HOVER_ENTER) },
            sendMove = { send(MotionEvent.ACTION_HOVER_MOVE) },
            sendExit = { send(MotionEvent.ACTION_HOVER_EXIT) },
        )
        if (outcome.hovering) mouseHoveringDisplays.add(displayId) else mouseHoveringDisplays.remove(displayId)
        return outcome
    }

    private fun injectMouseButton(displayId: Int, x: Int, y: Int, button: Int): String {
        val downTime = SystemClock.uptimeMillis()
        fun mouse(action: Int, buttons: Int): MotionEvent = mouseEvent(x, y, downTime, action, buttons)
        /** 反射设置 @hide 的 MotionEvent.setActionButton；失败返回原因，调用方计入该阶段失败。 */
        fun actionButton(ev: MotionEvent): String? = MouseButtonSequence.configureActionButton(button) { b ->
            MotionEvent::class.java.getMethod("setActionButton", Int::class.javaPrimitiveType).invoke(ev, b)
        }
        /** 发送已准备好的事件并返回失败原因：成功 null，失败为当时的 inputError（逐阶段即时捕获，互不覆盖）。 */
        fun sendPrepared(ev: MotionEvent): String? =
            if (sendAsync(displayId, ev)) null else inputError.ifBlank { "inject failed" }
        fun sendButtonEvent(action: Int, buttons: Int): String? {
            val ev = mouse(action, buttons)
            val setupError = actionButton(ev)
            if (setupError != null) {
                // 设置失败：不发送这帧未正确配置的按键事件，但必须回收事件；后续清理阶段由序列继续执行。
                ev.recycle()
                return setupError
            }
            return sendPrepared(ev)
        }
        // 四阶段全部检查结果；DOWN 成功后无论中间哪一步失败都会继续发 RELEASE / UP 清理。
        // 每次 mouse() 产出的事件都由 sendAsync（或设置失败分支）负责 recycle。
        val outcome = MouseButtonSequence.run(
            sendDown = { sendPrepared(mouse(MotionEvent.ACTION_DOWN, button)) },
            sendPress = { sendButtonEvent(MotionEvent.ACTION_BUTTON_PRESS, button) },
            sendRelease = { sendButtonEvent(MotionEvent.ACTION_BUTTON_RELEASE, 0) },
            sendUp = { sendPrepared(mouse(MotionEvent.ACTION_UP, 0)) },
        )
        return MouseButtonSequence.reply(outcome)
    }


    override fun startAmapActivity(displayId: Int, layout: Int, entry: Int, admission: IMapCardTouchAdmission?): String {
        val scene = MapPresentation.entries.firstOrNull { it.mode == layout } ?: return "ERR invalid map layout"
        val target = AmapEntry.entries.getOrNull(entry) ?: return "ERR invalid AMap entry"
        if (admission == null) return "ERR map activity admission missing"
        fun mapDisplay() = displays[displayId]?.display?.takeIf { it.isValid && it.name == "dexcar-map-amap" }
        val expected = synchronized(lock) { mapDisplay() } ?: return "ERR map display missing"
        val identity = android.os.Binder.clearCallingIdentity()
        return try {
            ShellAmapActivity.start(amapStartArguments(displayId, scene, target)) {
                synchronized(lock) { mapDisplay() === expected && admission.isCurrent() }
            }
        } catch (error: Exception) {
            "ERR map activity ${error.cause?.message ?: error.message}"
        } finally { android.os.Binder.restoreCallingIdentity(identity) }
    }

    override fun touchMapCard(displayId: Int, event: MotionEvent, admission: IMapCardTouchAdmission?): String {
        if (admission != null) return injectTouchEvent(displayId, event, admission)
        event.recycle()
        return "ERR map input admission missing"
    }

    private fun injectTouchEvent(displayId: Int, event: MotionEvent, admission: IMapCardTouchAdmission? = null): String = synchronized(lock) {
        if (!displays.containsKey(displayId)) {
            event.recycle()
            return@synchronized "ERR display=$displayId missing"
        }
        if (!ensureInput()) {
            event.recycle()
            return@synchronized "ERR $inputError"
        }
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        if (admission == null) {
            // The legacy caller passes an unguarded event. sendAsync owns its unmarshalled copy.
            return@synchronized if (sendAsync(displayId, event)) "OK" else "ERR $inputError"
        }
        try {
            setDisplayIdMethod!!.invoke(event, displayId)
            val state = mapTouches.getOrPut(displayId) { ShellMapTouchState() }
            val sent = state.dispatch(admission.asBinder(), event.downTime, event.actionMasked, admission::isCurrent) {
                // Resolve gesture edges before releasing the display lock. Moves stay asynchronous
                // on the resolved stream, and are drained by the terminal edge before handoff.
                val mode = if (event.actionMasked == MotionEvent.ACTION_MOVE) 0 else 1
                injectMethod!!.invoke(inputManager, event, mode) != false
            }
            if (sent) "OK" else "ERR map input retired or rejected"
        } catch (error: Exception) {
            "ERR map input ${error.javaClass.simpleName}: ${error.message}"
        } finally {
            event.recycle()
        }
    }

    override fun consoleKey(displayId: Int, keyCode: Int, metaState: Int): String = synchronized(lock) {
        if (displayId <= 0 || !displays.containsKey(displayId)) return@synchronized "ERR display missing"
        if (!ensureInput()) return@synchronized "ERR $inputError"
        val downTime = SystemClock.uptimeMillis()
        fun inject(action: Int): Boolean {
            val event = android.view.KeyEvent(downTime, SystemClock.uptimeMillis(), action, keyCode, 0,
                metaState, android.view.KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD)
            setDisplayIdMethod!!.invoke(event, displayId)
            return injectMethod!!.invoke(inputManager, event, 0) != false
        }
        runCatching {
            if (inject(android.view.KeyEvent.ACTION_DOWN) && inject(android.view.KeyEvent.ACTION_UP)) "OK"
            else "ERR key injection"
        }.getOrElse { "ERR ${it.javaClass.simpleName}" }
    }

    private fun sendAsync(displayId: Int, event: MotionEvent): Boolean {
        if (!ensureInput()) return false
        return try {
            setDisplayIdMethod!!.invoke(event, displayId)
            // 0 = INJECT_INPUT_EVENT_MODE_ASYNC：立即返回，不阻塞触摸线程
            val ok = injectMethod!!.invoke(inputManager, event, 0) != false
            if (!ok) {
                // 0 = ASYNC 模式下原生返回 false 只有两类原因：事件校验失败，或 InputVerifier
                // 判定注入流不一致（例如重复 HOVER_ENTER、DOWN/UP 不成对）。把动作类型带回来，
                // 下一轮日志才能直接看出是哪一帧被拒，而不是只看到 “inject 返回 false”。
                val action = MotionEvent.actionToString(event.actionMasked)
                inputError = "inject 返回 false (display=$displayId action=$action)"
            }
            ok
        } catch (t: Throwable) {
            inputError = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "inject(async) 失败: $t")
            false
        } finally {
            event.recycle()
        }
    }

    override fun tap(displayId: Int, x: Int, y: Int): String {        if (!ensureInput()) return "ERR $inputError"
        val t0 = SystemClock.elapsedRealtimeNanos()
        val downTime = SystemClock.uptimeMillis()
        val ok = send(displayId, single(displayId, MotionEvent.ACTION_DOWN, x.toFloat(), y.toFloat(), downTime)) &&
            run { SystemClock.sleep(40); true } &&
            send(displayId, single(displayId, MotionEvent.ACTION_UP, x.toFloat(), y.toFloat(), downTime))
        val us = (SystemClock.elapsedRealtimeNanos() - t0) / 1000
        return if (ok) "OK $us" else "ERR inject 返回 false（$inputError）"
    }

    override fun swipe(displayId: Int, x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): String {
        if (!ensureInput()) return "ERR $inputError"
        val t0 = SystemClock.elapsedRealtimeNanos()
        val downTime = SystemClock.uptimeMillis()
        val duration = durationMs.coerceAtLeast(120)
        val steps = (duration / 20).coerceAtLeast(6)
        var ok = send(displayId, single(displayId, MotionEvent.ACTION_DOWN, x1.toFloat(), y1.toFloat(), downTime))
        for (i in 1 until steps) {
            val f = i.toFloat() / steps
            ok = send(
                displayId,
                single(
                    displayId,
                    MotionEvent.ACTION_MOVE,
                    x1 + (x2 - x1) * f,
                    y1 + (y2 - y1) * f,
                    downTime,
                ),
            ) && ok
            SystemClock.sleep(8)
        }
        ok = send(displayId, single(displayId, MotionEvent.ACTION_UP, x2.toFloat(), y2.toFloat(), downTime)) && ok
        val us = (SystemClock.elapsedRealtimeNanos() - t0) / 1000
        return if (ok) "OK $us" else "ERR inject 返回 false（$inputError）"
    }

    override fun pinch(
        displayId: Int,
        cx: Int,
        cy: Int,
        fromRadius: Int,
        toRadius: Int,
        steps: Int,
    ): String {
        if (!ensureInput()) return "ERR $inputError"
        val t0 = SystemClock.elapsedRealtimeNanos()
        val downTime = SystemClock.uptimeMillis()
        val pointerDown = MotionEvent.ACTION_POINTER_DOWN or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        val pointerUp = MotionEvent.ACTION_POINTER_UP or (1 shl MotionEvent.ACTION_POINTER_INDEX_SHIFT)
        var ok = send(displayId, multi(displayId, downTime, MotionEvent.ACTION_DOWN, floatArrayOf(cx - fromRadius.toFloat()), floatArrayOf(cy.toFloat())))
        ok = send(
            displayId,
            multi(
                displayId,
                downTime,
                pointerDown,
                floatArrayOf((cx - fromRadius).toFloat(), (cx + fromRadius).toFloat()),
                floatArrayOf(cy.toFloat(), cy.toFloat()),
            ),
        ) && ok
        val n = steps.coerceAtLeast(4)
        for (i in 1..n) {
            val f = i.toFloat() / n
            val half = fromRadius + (toRadius - fromRadius) * f
            ok = send(
                displayId,
                multi(
                    displayId,
                    downTime,
                    MotionEvent.ACTION_MOVE,
                    floatArrayOf(cx - half, cx + half),
                    floatArrayOf(cy.toFloat(), cy.toFloat()),
                ),
            ) && ok
            SystemClock.sleep(10)
        }
        ok = send(
            displayId,
            multi(
                displayId,
                downTime,
                pointerUp,
                floatArrayOf((cx - toRadius).toFloat(), (cx + toRadius).toFloat()),
                floatArrayOf(cy.toFloat(), cy.toFloat()),
            ),
        ) && ok
        ok = send(
            displayId,
            multi(displayId, downTime, MotionEvent.ACTION_UP, floatArrayOf((cx - toRadius).toFloat()), floatArrayOf(cy.toFloat())),
        ) && ok
        val us = (SystemClock.elapsedRealtimeNanos() - t0) / 1000
        return if (ok) "OK $us" else "ERR inject 返回 false（$inputError）"
    }

    private fun ensureInput(): Boolean {
        if (inputManager != null && injectMethod != null && setDisplayIdMethod != null) return true
        // 服务刚起来时 appContext / InputManager 偶尔还没就绪；连续重试，
        // 避免一次瞬时失败后整段触摸都报 “未初始化”。
        repeat(3) {
            inputError = "未初始化"
            val ctx = appContext
            if (ctx == null) {
                inputError = "Context 尚未就绪"
                Thread.sleep(35L)
                return@repeat
            }
            val im = ctx.getSystemService(Context.INPUT_SERVICE)
            if (im == null) {
                inputError = "INPUT_SERVICE 不可用"
                Thread.sleep(35L)
                return@repeat
            }
            inputManager = im
            injectMethod = runCatching {
                im.javaClass.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
            }.getOrElse {
                inputError = "injectInputEvent 反射失败: ${it.message}"
                null
            }
            setDisplayIdMethod = runCatching {
                InputEvent::class.java.getMethod("setDisplayId", Int::class.javaPrimitiveType)
            }.getOrElse {
                inputError = "setDisplayId 反射失败: ${it.message}"
                null
            }
            if (injectMethod != null && setDisplayIdMethod != null) return true
            Thread.sleep(35L)
        }
        return false
    }

    private fun single(displayId: Int, action: Int, x: Float, y: Float, downTime: Long): MotionEvent {
        val now = SystemClock.uptimeMillis()
        val ev = MotionEvent.obtain(
            if (action == MotionEvent.ACTION_DOWN) now else downTime,
            now,
            action,
            x,
            y,
            1f,
            1f,
            0,
            1f,
            1f,
            0,
            0,
        )
        ev.source = InputDevice.SOURCE_TOUCHSCREEN
        return ev
    }

    private fun multi(
        displayId: Int,
        downTime: Long,
        action: Int,
        xs: FloatArray,
        ys: FloatArray,
    ): MotionEvent {
        val props = Array(xs.size) { i ->
            MotionEvent.PointerProperties().apply {
                id = i
                toolType = MotionEvent.TOOL_TYPE_FINGER
            }
        }
        val coords = Array(xs.size) { i ->
            MotionEvent.PointerCoords().apply {
                x = xs[i]
                y = ys[i]
                pressure = 1f
                size = 1f
            }
        }
        return MotionEvent.obtain(
            downTime,
            SystemClock.uptimeMillis(),
            action,
            xs.size,
            props,
            coords,
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0,
        )
    }

    private fun send(displayId: Int, event: MotionEvent): Boolean {
        if (!ensureInput()) return false
        return try {
            setDisplayIdMethod!!.invoke(event, displayId)
            val result = injectMethod!!.invoke(inputManager, event, 2)
            result !is Boolean || result
        } catch (t: Throwable) {
            inputError = "${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "inject 失败: $t")
            false
        } finally {
            event.recycle()
        }
    }

    private companion object {
        private const val TAG = "DexCar-SpikeShell"
        @Volatile private var staticAppContext: Context? = null
        private const val IDLE_TIMEOUT_MS = 3 * 60_000L
        /** DeX 虚拟屏的合成刷新率默认值（实际由调用方传 refreshHz 对齐编码器）。 */
        private const val DEX_REFRESH_RATE_HZ = 60f
        private val lock = Any()
        @Volatile private var serviceInstance: SpikeShellService? = null
        private var display: VirtualDisplay? = null
        private val displays = LinkedHashMap<Int, VirtualDisplay>()
        /** overlay displayId -> its mirror VirtualDisplay (value also lives in [displays] under overlayId). */
        private val overlayMirrors = LinkedHashMap<Int, VirtualDisplay>()
        private val displaySizes = LinkedHashMap<Int, Triple<Int, Int, Int>>()
        private val displayCreationFlags = LinkedHashMap<Int, Int>()
        private val mapTouches = mutableMapOf<Int, ShellMapTouchState<IBinder>>()
        /** 已成功注入过 HOVER_ENTER、系统侧指针仍处于 hovering 的 display；只在 lock 内读写。 */
        private val mouseHoveringDisplays = HashSet<Int>()
        private val displayLease = DisplayOwnerLease<IBinder>(lock) {
            val count = displays.size
            releaseDisplaysLocked()
            // 宿主进程崩溃/连接断开时也必须恢复物理主屏供电，否则面板会一直停在被我们断电的状态。
            if (physicalScreenOff) {
                runCatching { serviceInstance?.setPhysicalScreenPower(true) }
            }
            Log.i(TAG, "display owner retired released=$count screenRestored=${!physicalScreenOff}")
        }
        private fun releaseDisplaysLocked() {
            runCatching { serviceInstance?.hideLockTaskbar() }
            val hadOverlay = overlayMirrors.isNotEmpty()
            displays.values.forEach { runCatching { it.release() } }
            displays.clear()
            if (hadOverlay) {
                // 先清掉仍停在 overlay 屏、却沿用手机主屏密度的旧任务：直接移除 overlay 屏时系统会把它们
                // 搬回手机主屏且不重建布局（微信表现为只剩标题栏/横屏放大画面）。
                runCatching { cleanupStaleOverlayTasksLocked() }
                    .onFailure { Log.w(TAG, "cleanupStaleOverlayTasks failed: $it") }
            }
            overlayMirrors.clear()
            if (hadOverlay) clearOverlayDisplaySetting()
            displaySizes.clear()
            displayCreationFlags.clear()
            mapTouches.clear()
            mouseHoveringDisplays.clear()
            display = null
        }

        /**
         * 会话结束/启动清理 overlay 屏前，force-stop 仍停留在 overlay 屏、但当前配置密度与
         * overlay 屏明显不符（沿用手机主屏 600dpi）的应用任务。这类任务随 overlay 移除被系统
         * 搬回手机主屏时不会重建布局，手机侧会显示异常（微信只剩标题栏/底栏或横屏放大）。
         */
        private fun cleanupStaleOverlayTasksLocked(
            overlayDpiMap: Map<Int, Int> = overlayMirrors.keys.associateWith { displaySizes[it]?.third ?: 0 },
        ) {
            if (overlayDpiMap.isEmpty()) return
            val dump = runCatching {
                val process = Runtime.getRuntime().exec(
                    arrayOf(
                        "sh", "-c",
                        "timeout 2 dumpsys activity activities 2>/dev/null | " +
                            "grep -E '^Display #|\\* Task\\{|^ *CurrentConfiguration=\\{'",
                    ),
                )
                try {
                    val text = process.inputStream.bufferedReader().use { it.readText() }
                    if (!process.waitFor(4, TimeUnit.SECONDS)) {
                        process.destroy()
                    }
                    text
                } finally {
                    runCatching { process.inputStream.close() }
                    runCatching { process.errorStream.close() }
                }
            }.getOrNull().orEmpty()
            if (dump.isBlank()) return
            val selfPkg = staticAppContext?.packageName
            val targets = DexWindowControl.staleOverlayTaskPackages(
                dump,
                overlayDpiMap,
                excludePackages = setOfNotNull(selfPkg),
            )
            if (targets.isEmpty()) return
            Log.i(TAG, "cleanupStaleOverlayTasks force-stop=$targets")
            SpikeReport.add("SHELL", "cleanupStaleOverlayTasks force-stop=$targets")
            for (pkg in targets) {
                runCatching {
                    val stopProcess = Runtime.getRuntime().exec(arrayOf("am", "force-stop", pkg))
                    try {
                        if (!stopProcess.waitFor(3, TimeUnit.SECONDS)) {
                            stopProcess.destroy()
                        }
                    } finally {
                        runCatching { stopProcess.inputStream.close() }
                        runCatching { stopProcess.errorStream.close() }
                    }
                }.onFailure { Log.w(TAG, "force-stop $pkg failed: $it") }
            }
        }

        private const val OVERLAY_SETTING_KEY = "overlay_display_devices"

        private fun writeOverlaySetting(ctx: Context, value: String?): String {
            // SettingsProvider checks the attribution package against calling UID (shell=2000),
            // so the app context (io.github...) is rejected. Use com.android.shell's context
            // first, then fall back to the settings CLI in the same shell process.
            val shellCtx = runCatching { ctx.createPackageContext("com.android.shell", 0) }.getOrNull()
            if (shellCtx != null) {
                runCatching {
                    android.provider.Settings.Global.putString(shellCtx.contentResolver, OVERLAY_SETTING_KEY, value)
                    return "resolver"
                }.onFailure { Log.w(TAG, "overlay setting via shell context failed: $it") }
            }
            return runCatching {
                val cmd = if (value == null) {
                    arrayOf("settings", "delete", "global", OVERLAY_SETTING_KEY)
                } else {
                    arrayOf("settings", "put", "global", OVERLAY_SETTING_KEY, value)
                }
                val process = Runtime.getRuntime().exec(cmd)
                try {
                    val done = process.waitFor(3, TimeUnit.SECONDS)
                    if (!done) { process.destroy(); "ERR settings timeout" }
                    else if (process.exitValue() == 0) "exec" else "ERR settings exit=${process.exitValue()}"
                } finally {
                    runCatching { process.inputStream.close() }
                    runCatching { process.errorStream.close() }
                }
            }.getOrElse { "ERR ${it.javaClass.simpleName}: ${it.message}" }
        }

        private fun clearOverlayDisplaySetting() {
            val ctx = staticAppContext ?: return
            val r = writeOverlaySetting(ctx, null)
            if (r.startsWith("ERR")) Log.w(TAG, "clear overlay setting failed: $r")
        }

        /** SurfaceControl 显示电源模式：OFF=硬件断电，NORMAL=正常点亮。 */
        private const val POWER_MODE_OFF = 0
        private const val POWER_MODE_NORMAL = 2

        private var physicalScreenOff = false
    }
}

/** Called with the shell display lock held, immediately before the input-manager transaction. */
internal inline fun sendIfMapCardLayoutCurrent(noinline isCurrent: (() -> Boolean)?, inject: () -> Boolean): Boolean =
    isCurrent?.invoke() != false && inject()
