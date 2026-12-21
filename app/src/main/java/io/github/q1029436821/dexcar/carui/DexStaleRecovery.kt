package io.github.q1029436821.dexcar.carui

import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import io.github.q1029436821.dexcar.spike.MapCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * 异常退出后的系统状态自愈。
 *
 * 投屏会话会通过 Journal 修改 DeX 兼容性覆盖（FORCE_RESIZE_APP / 方向覆盖）、Global 开关、
 * 锁屏亮度与息屏时间，并可能持有 shell FULL_WAKE_LOCK。正常断开由 stopLocked 还原；
 * 但如果进程被强停、崩溃或被系统回收，清理协程来不及执行，残留覆盖会继续作用在手机主屏的
 * 微信/地图等应用上（例如方向覆盖导致应用窗口行为异常、返回手势失效），亮度/超时与
 * WakeLock 也会继续耗电。
 *
 * 因此在 Shizuku 就绪且当前没有投屏会话时，进程启动后主动做一次幂等清理：
 * 1. [DexScreen.exit]：释放残留 FULL_WAKE_LOCK，按 Journal 还原亮度/超时/Global 开关；
 * 2. [DexCompat.restore]：按 Journal 回滚四类 platform_compat 覆盖；
 * 3. [DexSettingsJournal.restoreStale]：兜底清理仍挂着的设置记录。
 *
 * [exclusive] 与建屏/锁屏隐藏的入口串行：清理先拿到锁时先还原旧状态，会话准备再读取干净原值；
 * 会话准备先拿到锁时，清理需等待其结束并重新确认会话仍空闲后才继续，避免误还原
 * 正在生效的新会话设置。
 */
internal object DexStaleRecovery {
    private const val TAG = "DEX-RECOVER"
    private val gate = Mutex()

    /** 只有 Shizuku 可用且没有活动投屏时才允许清理残留。 */
    internal fun shouldRecover(ready: Boolean, hasSession: Boolean, casting: Boolean): Boolean =
        ready && !hasSession && !casting

    /** 串行化“启动自愈”和“会话系统设置准备/进入锁屏守护”。 */
    suspend fun <T> exclusive(block: suspend () -> T): T = gate.withLock { block() }

    /**
     * 空闲时幂等还原上次异常退出留下的系统状态。返回一行可写入日志的摘要。
     * 会话进行中直接跳过，不碰当前会话写入的设置和兼容覆盖。
     */
    suspend fun recoverIfIdle(reason: String): String = gate.withLock {
        val ready = ShizukuTools.isReady
        val hasSession = DexCarRepo.hasCurrentSession
        val casting = CarUiCaster.running
        if (!shouldRecover(ready, hasSession, casting)) {
            val skip = "跳过($reason) ready=$ready session=$hasSession casting=$casting"
            DexCarRepo.log("$TAG: $skip")
            return@withLock skip
        }
        val screen = try {
            DexScreen.exit()
            "ok"
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            DexCarRepo.log("$TAG: 锁屏/亮度残留清理异常 ${t.javaClass.simpleName}: ${t.message}")
            "err=${t.javaClass.simpleName}"
        }
        val compat = try {
            DexCompat.restore("启动自愈")
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            DexCarRepo.log("$TAG: 兼容覆盖自愈异常 ${t.javaClass.simpleName}: ${t.message}")
            "err=${t.javaClass.simpleName}"
        }
        val mapCompat = try {
            MapCompat.restoreStale("启动自愈")
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            DexCarRepo.log("$TAG: 地图兼容覆盖自愈异常 ${t.javaClass.simpleName}: ${t.message}")
            "err=${t.javaClass.simpleName}"
        }
        val settings = try {
            when (val r = DexSettingsJournal.restoreStale()) {
                is DexSettingsJournal.RestoreResult.Complete -> "complete"
                is DexSettingsJournal.RestoreResult.Pending -> "pending=${r.keys.size}"
                is DexSettingsJournal.RestoreResult.Failed -> "failed=${r.reason}"
            }
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            DexCarRepo.log("$TAG: 设置日志自愈异常 ${t.javaClass.simpleName}: ${t.message}")
            "err=${t.javaClass.simpleName}"
        }
        val summary = "自愈完成 reason=$reason screen=$screen compat=$compat mapCompat=$mapCompat settings=$settings"
        DexCarRepo.log("$TAG: $summary")
        summary
    }
}