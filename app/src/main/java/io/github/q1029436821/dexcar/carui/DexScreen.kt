package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 锁屏期间的“熄屏隐藏”，不再在连接建立时长期压最低亮度。
 *
 * 实测（S24+ / One UI 8.5）：按电源键真正锁屏后，物理屏进入 DOZE，VirtualDisplay
 * 的合成会被系统按 1fps 限流，编码器随之停摆；PARTIAL_WAKE_LOCK、ALWAYS_UNLOCKED、
 * OWN_DISPLAY_GROUP 都救不回来。因此锁屏保活仍需要把系统框架拉回 interactive，
 * 但只在这段锁屏隐藏期临时把亮度压到 0、超时拉满；解锁使用手机时立即恢复用户原值。
 *
 * 连接成功、正常亮屏使用时完全不改亮度/自动亮度/息屏时间（系统设置只读原值、
 * 写入前仍走 Journal 事务日志，异常退出可还原）。
 *
 * 若用户按电源键真正进入安全锁屏，CarUiCaster 的 ProjectionLockKeepAlive 会在熄屏时
 * 先调用 [hideForLock] 再 WAKEUP（不绕过密码）；锁屏状态下再次按电源键要求点亮时，
 * 会先 [showForUnlocked] 再唤醒，正常显示锁屏界面方便指纹/PIN 解锁。
 *
 * 实测 S24+（Android 16）锁屏窗口 NotificationShade 带 userActivityTimeout=5000，
 * 即使 screen_off_timeout 拉满，亮屏 5 秒后仍会自动 Doze 并再次发 ACTION_SCREEN_OFF；
 * 旧逻辑会把它误判为“用户再次按电源键要求解锁”，于是每 6 秒循环一次黑屏→正常亮屏。
 * 因此隐藏期间还要持有 shell FULL_WAKE_LOCK 阻止自动 Doze；用户真正按电源键仍会让
 * 锁屏进入 Dozing 并触发一次 SCREEN_OFF，从而走 SHOW_FOR_UNLOCK 正常点亮锁屏。
 * 解锁稳定或退出投屏时立即释放，避免长期占用。
 *
 * 0.3.0.43+：SettingsStore.lockScreenOff（实验性，默认关闭）改为“锁屏真息屏”，CarUiCaster
 * 不再调用本对象的 [hideForLock]/WAKEUP，并释放 FULL_WAKE_LOCK，让物理屏真正熄灭；
 * 默认仍走上述锁屏保活路径，只有用户在设置中手动开启该选项时才旁路。
 */
internal object DexScreen {
    private const val TAG = "DEX-SCREEN"
    private const val WAKE_LOCK_ACQUIRE = "cmd power set-wakelock acquire FULL_WAKE_LOCK"
    private const val WAKE_LOCK_RELEASE = "cmd power set-wakelock release FULL_WAKE_LOCK"

    /** 记录与还原顺序：先关自动亮度再压亮度，避免自动亮度在中间把值拉回去。 */
    private val KEYS = listOf("screen_brightness_mode", "screen_brightness", "screen_off_timeout")
    private val HIDDEN = mapOf(
        "screen_brightness_mode" to "0",
        "screen_brightness" to "0",
        "screen_off_timeout" to "2147483647",
    )
    private val HIDE_COMMAND = KEYS.joinToString("; ") {
        "settings put system $it ${HIDDEN.getValue(it)}"
    }

    private val lock = Mutex()
    @Volatile private var activeEntries: List<DexJournalCodec.Entry> = emptyList()
    @Volatile private var hidden = false
    @Volatile private var lockWakeHeld = false
    private var lastWakeLockFailureLogAt = 0L

    /** 当前是否处于锁屏隐藏（亮度 0）状态，供监控循环判断解锁恢复与二次电源键。 */
    val isHidden: Boolean get() = hidden
    val isLockWakeHeld: Boolean get() = lockWakeHeld

    /**
     * 连接建立：清理上次未完成的 Journal 记录与残留 WakeLock，不修改用户亮度/超时。
     *
     * [restoreStale] 默认 true 仅供独立调用方使用。DexCar 建屏流程在
     * DexDisplay.prepareGlobalSettings() 中已经执行过一次 restoreStale 并写入本次会话记录；
     * 随后必须传 false，否则会把本次刚记录的 font_scale 等当作旧残留立刻还原（字体 1.3→0.9 的根因）。
     */
    suspend fun enter(restoreStale: Boolean = true) = DexStaleRecovery.exclusive {
        if (!ShizukuTools.isReady) {
            DexCarRepo.log("$TAG: Shizuku 未就绪，连接期间保持用户亮度；锁屏隐藏暂不可用")
            return@exclusive
        }
        releaseLockWakeLocked("enter_cleanup", force = true)
        if (!restoreStale) {
            DexCarRepo.log("$TAG: 跳过二次残留恢复（建屏前 prepareGlobalSettings 已处理），保留本次会话设置")
            return@exclusive
        }
        val stale = runCatching { DexSettingsJournal.restoreStale() }.getOrNull()
        if (stale is DexSettingsJournal.RestoreResult.Pending) {
            DexCarRepo.log("$TAG: 仍有未恢复的旧设置记录 ${stale.keys}，锁屏隐藏会在恢复后可用")
        } else {
            DexCarRepo.log("$TAG: 连接期间保持用户亮度与息屏时间（仅在锁屏保活期间临时隐藏）")
        }
    }

    /**
     * 锁屏保活唤醒前调用：读取此刻用户原值并落盘 Journal，然后临时关闭自动亮度、
     * 亮度压到 0、息屏超时拉满。成功返回 true；失败时调用方不应唤醒屏幕，避免把
     * 锁屏以正常亮度点亮。
     */
    /** 物理面板断电方案下只拿/放 FULL_WAKE_LOCK，不写亮度/息屏设置。 */
    suspend fun ensureLockWake(reason: String): Boolean = lock.withLock {
        ensureLockWakeLocked(reason)
    }

    suspend fun releaseLockWake(reason: String): Boolean = lock.withLock {
        releaseLockWakeLocked(reason)
    }

    suspend fun hideForLock(): Boolean = lock.withLock {
        if (hidden) return@withLock ensureLockWakeLocked("already_hidden")
        if (!ShizukuTools.isReady) {
            DexCarRepo.log("$TAG: Shizuku 未就绪，跳过锁屏隐藏")
            return@withLock false
        }
        val pending = DexSettingsJournal.unresolvedKeys()
        if (pending == null) {
            DexCarRepo.log("$TAG: 恢复日志读取失败，跳过锁屏隐藏")
            return@withLock false
        }
        val blocked = KEYS.filter { "system|$it" in pending }
        if (blocked.isNotEmpty()) {
            DexCarRepo.log("$TAG: 这些键还有未解决恢复记录，跳过锁屏隐藏 $blocked")
            return@withLock false
        }

        val originals = HashMap<String, String>(KEYS.size)
        val read = DexSettingsJournal.readAll("system", KEYS)
        for (key in KEYS) {
            when (val r = read[key] ?: DexSettingsJournal.ReadResult.Fail("缺少输出")) {
                is DexSettingsJournal.ReadResult.Ok -> {
                    val v = r.value
                    if (v == null) {
                        DexCarRepo.log("$TAG: $key 原值不存在，跳过锁屏隐藏")
                        return@withLock false
                    }
                    originals[key] = v
                }
                is DexSettingsJournal.ReadResult.Fail -> {
                    DexCarRepo.log("$TAG: $key 原值读取失败（${r.reason}），跳过锁屏隐藏")
                    return@withLock false
                }
            }
        }

        val fresh = mutableListOf<DexJournalCodec.Entry>()
        for (key in KEYS) {
            val applied = HIDDEN.getValue(key)
            val id = DexSettingsJournal.record("system", key, originals[key], applied)
            if (id == null) {
                DexSettingsJournal.completeIds(fresh.map { it.id })
                DexCarRepo.log("$TAG: 原值无法落盘，放弃锁屏隐藏")
                return@withLock false
            }
            fresh += DexJournalCodec.Entry(id, "system", key, originals[key], applied)
        }

        val r = runCatching { ShizukuTools.exec(HIDE_COMMAND, 4_000) }.getOrNull()
        if (r == null || r.code != 0) {
            // 命令未成功执行时把刚写入的记录作废，避免留下假事务阻塞下次隐藏。
            DexSettingsJournal.completeIds(fresh.map { it.id })
            DexCarRepo.log("$TAG: 写隐藏设置失败 exit=${r?.code} err=${r?.err?.take(60)}")
            return@withLock false
        }
        activeEntries = fresh
        hidden = true
        val wakeReady = ensureLockWakeLocked("hide")
        if (wakeReady) {
            DexCarRepo.log("$TAG: 锁屏隐藏已开启（仅锁屏保活期间；解锁立即恢复原亮度） ids=${fresh.map { it.id }}")
        } else {
            DexCarRepo.log("$TAG: 隐藏设置已写入，但 FULL_WAKE_LOCK 未持有，等待保活循环重试")
        }
        wakeReady
    }

    /**
     * 锁屏隐藏状态下、WAKEUP 唤醒完成后再次压回 0 亮度。
     * 某些 One UI 版本在熄屏期间写入的亮度不会立即生效，或会在 WAKEUP 时恢复点亮前的亮度，
     * 因此唤醒后短时间重发一次隐藏设置，确保锁屏界面确实黑屏而不是长亮。
     */
    suspend fun reapplyHidden(): Boolean = lock.withLock {
        if (!hidden) return@withLock true
        if (!ShizukuTools.isReady) return@withLock false
        if (!ensureLockWakeLocked("reapply")) return@withLock false
        val r = runCatching { ShizukuTools.exec(HIDE_COMMAND, 4_000) }.getOrNull()
        val ok = r != null && r.code == 0
        if (!ok) {
            DexCarRepo.log("$TAG: 锁屏隐藏复写失败 exit=${r?.code} err=${r?.err?.take(60)}")
        }
        ok
    }

    /**
     * 解锁/需要使用手机时恢复用户原来的亮度、自动亮度与息屏时间。
     * 返回 false 表示仍有记录未还原，调用方可稍后重试。
     */
    suspend fun showForUnlocked(): Boolean = lock.withLock {
        releaseLockWakeLocked("unlock")
        if (!hidden) return@withLock true
        val entries = activeEntries
        if (entries.isEmpty()) {
            hidden = false
            return@withLock true
        }
        val r = DexSettingsJournal.restoreSession(entries)
        val ok = r.retained == 0
        if (ok) {
            activeEntries = emptyList()
            hidden = false
        }
        DexCarRepo.log(
            "$TAG: 锁屏隐藏已关闭 已还原=${r.restored} 已清=${r.dropped} 保留=${r.retained} 清理写盘=${r.cleared}",
        )
        ok
    }

    /** 退出投屏：若仍处于隐藏状态立即恢复；否则只清理可能残留的旧记录与 WakeLock。 */
    suspend fun exit() = lock.withLock {
        releaseLockWakeLocked("exit", force = true)
        if (hidden) {
            val r = DexSettingsJournal.restoreSession(activeEntries)
            DexCarRepo.log(
                "$TAG: 退出恢复亮屏 已还原=${r.restored} 已清=${r.dropped} 保留=${r.retained} 清理写盘=${r.cleared}",
            )
            activeEntries = emptyList()
            hidden = false
        } else {
            runCatching { DexSettingsJournal.restoreStale() }
        }
        Unit
    }

    /**
     * 隐藏锁屏必须同时持有 FULL_WAKE_LOCK：三星锁屏窗口固定 5 秒自动 Doze，
     * 单靠 screen_off_timeout 无法阻止 ACTION_SCREEN_OFF 反复打断虚拟屏与编码器。
     * WakeLock 由 shell 持有，解锁或退出时必须释放；进入连接时先清理一次上次残留。
     */
    private suspend fun ensureLockWakeLocked(reason: String): Boolean {
        if (lockWakeHeld) return true
        if (!ShizukuTools.isReady) return false
        val r = runCatching { ShizukuTools.exec(WAKE_LOCK_ACQUIRE, 4_000) }.getOrNull()
        val ok = r != null && r.code == 0
        if (ok) {
            lockWakeHeld = true
            lastWakeLockFailureLogAt = 0L
            DexCarRepo.log("$TAG: 锁屏保活 FULL_WAKE_LOCK 已持有（阻止锁屏 5 秒自动 Doze） reason=$reason")
        } else {
            val now = android.os.SystemClock.elapsedRealtime()
            if (now - lastWakeLockFailureLogAt >= 10_000L) {
                lastWakeLockFailureLogAt = now
                DexCarRepo.log("$TAG: 锁屏保活 FULL_WAKE_LOCK 获取失败 reason=$reason exit=${r?.code} err=${r?.err?.take(80)}")
            }
        }
        return ok
    }

    private suspend fun releaseLockWakeLocked(reason: String, force: Boolean = false): Boolean {
        if (!lockWakeHeld && !force) return true
        if (!ShizukuTools.isReady) {
            if (lockWakeHeld) DexCarRepo.log("$TAG: Shizuku 未就绪，FULL_WAKE_LOCK 暂未释放 reason=$reason")
            return false
        }
        var r: io.github.q1029436821.dexcar.shizuku.ExecResult? = null
        var ok = false
        for (attempt in 0 until 2) {
            r = runCatching { ShizukuTools.exec(WAKE_LOCK_RELEASE, 4_000) }.getOrNull()
            // 没有持有过时 release 会抛 under-locked；这代表已经处于释放态，不是失败。
            ok = r?.code == 0 || r?.err?.contains("under-locked", ignoreCase = true) == true
            if (ok) break
        }
        if (ok) {
            val wasHeld = lockWakeHeld
            lockWakeHeld = false
            if (wasHeld) DexCarRepo.log("$TAG: 锁屏保活 FULL_WAKE_LOCK 已释放 reason=$reason")
        } else {
            DexCarRepo.log("$TAG: 锁屏保活 FULL_WAKE_LOCK 释放失败 reason=$reason exit=${r?.code} err=${r?.err?.take(80)}")
        }
        return ok
    }
}

/** 锁屏隐藏/解锁恢复的纯状态判断，便于 JVM 单测覆盖边界。 */
internal object DexScreenPolicy {
    enum class BeforeWake { HIDE_FOR_LOCK, SHOW_FOR_UNLOCK }

    /**
     * 熄屏保活即将唤醒框架前，决定隐藏还是显示锁屏：
     * - 已处于隐藏锁屏且明确是用户按电源键熄屏/亮屏（[powerKeySleep] 为 true）时，
     *   才先恢复原亮度再唤醒，避免黑屏上无法输入 PIN；
     * - 其余情况（首次按电源键锁屏、自动息屏、超时、Doze、车机触摸引起的状态抖动）：
     *   一律先隐藏再唤醒，避免手机在车机操作期间突然亮屏。
     *
     * 旧实现把 `interactive=false` / 任意 `SCREEN_OFF` 都当成“再次按电源键”，但系统自动息屏
     * 也会产生同样状态，导致锁屏保活每次超时都把手机点亮，随后解锁让车机任务栏被收起。
     */
    fun beforeWake(
        screenOffEvent: Boolean,
        hidden: Boolean,
        keyguardShowing: Boolean,
        interactive: Boolean? = null,
        withinGrace: Boolean = false,
        powerKeySleep: Boolean = false,
    ): BeforeWake {
        // 自己刚把屏幕 WAKEUP 后的唤醒宽限期内，排队到达的 SCREEN_OFF / 非 interactive
        // 事件属于上一次熄屏的滞后广播，不能当成“用户再次按电源键解锁”，否则会把
        // 刚隐藏的黑屏重新点亮并释放 FULL_WAKE_LOCK。
        if (withinGrace || !hidden || !keyguardShowing) return BeforeWake.HIDE_FOR_LOCK
        // 系统已经 interactive（例如 WAKEUP 已生效后才收到旧 SCREEN_OFF 广播）时同样
        // 不是新的解锁请求；保持隐藏，等待真正的熄屏/解锁状态。
        if (interactive == true) return BeforeWake.HIDE_FOR_LOCK
        return if (powerKeySleep) BeforeWake.SHOW_FOR_UNLOCK else BeforeWake.HIDE_FOR_LOCK
    }

    /**
     * 从 `dumpsys power` 的休眠原因里识别“用户明确按电源键”。
     * 只有正向识别到电源键才允许显示锁屏；输出缺失/超时/超时息屏/应用熄屏都按否处理，
     * 宁可保持隐藏也不能让自动息屏把手机点亮。
     */
    fun explicitPowerKeySleep(powerDump: String): Boolean {
        if (powerDump.isBlank()) return false
        return powerDump.lineSequence()
            .filter { it.contains("SleepReason", ignoreCase = true) || it.contains("sleep_reason", ignoreCase = true) }
            .map { it.substringAfter('=', it).lowercase() }
            .any { value ->
                "power button" in value || "power_button" in value ||
                    "power key" in value || "power_key" in value || "powerkey" in value
            }
    }

    /**
     * 屏幕亮着且已真正解锁（不在锁屏、不是 device-locked）时，应恢复用户亮度。
     * [settled] 要求解锁状态已经稳定（USER_PRESENT 或持续超过宽限期），
     * 避免 WAKEUP 后 keyguard 尚未标记完成的一瞬间把隐藏中锁屏误判为已解锁。
     */
    fun shouldRestoreForUse(
        interactive: Boolean?,
        keyguardShowing: Boolean,
        deviceLocked: Boolean?,
        hidden: Boolean,
        settled: Boolean = true,
    ): Boolean = hidden && settled && interactive == true && !keyguardShowing && deviceLocked != true
}