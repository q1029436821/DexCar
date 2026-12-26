package io.github.q1029436821.dexcar.carui

/**
 * 投屏期间物理主屏断电策略：
 * - 投屏运行后给物理面板断电（SurfaceControl setDisplayPowerMode OFF），但系统框架保持
 *   interactive，独立显示组的 VirtualDisplay 继续 60fps 合成；
 * - 用户明确按电源键/解锁手机时恢复面板供电，手机可正常使用；
 * - 用户把手机熄屏/锁屏后重新切回投屏断电态；
 * - 投屏结束必须恢复面板供电，避免留下黑屏。
 *
 * 只做状态决策，不直接调用 binder；真实断电/点亮与结果由 CarUiCaster 喂回。
 */
internal class PhysicalPanelPolicy(
    private val retryIntervalMs: Long = 5_000L,
    private val maxOffAttempts: Int = 3,
) {
    enum class State { IDLE, PROJECTION_OFF, USER_VISIBLE }
    enum class Action { NONE, POWER_OFF, POWER_ON }

    @Volatile
    var state: State = State.IDLE
        private set

    private var offAttempts = 0
    private var lastOffAttemptAt = Long.MIN_VALUE
    private var restoreInFlight = false

    /** 新投屏会话开始：清空上一会话的失败退避与状态。 */
    @Synchronized
    fun reset() {
        state = State.IDLE
        offAttempts = 0
        lastOffAttemptAt = Long.MIN_VALUE
        restoreInFlight = false
    }

    /** 投屏运行中周期调用：尚未断电时按退避发起物理屏断电。 */
    @Synchronized
    fun requestProjectionOff(now: Long): Action {
        if (state != State.IDLE) return Action.NONE
        if (offAttempts >= maxOffAttempts) return Action.NONE
        if (lastOffAttemptAt != Long.MIN_VALUE && now - lastOffAttemptAt < retryIntervalMs) return Action.NONE
        lastOffAttemptAt = now
        return Action.POWER_OFF
    }

    @Synchronized
    fun onPowerOffResult(ok: Boolean) {
        if (ok) {
            state = State.PROJECTION_OFF
            offAttempts = 0
        } else if (state == State.IDLE) {
            offAttempts++
        }
    }

    /** 用户明确唤醒/解锁手机：投屏断电态下需要点亮物理屏。 */
    @Synchronized
    fun onUserAwake(): Action = if (state == State.PROJECTION_OFF) Action.POWER_ON else Action.NONE

    /** 用户把手机熄屏/锁屏：从用户可见态回到投屏断电态。 */
    @Synchronized
    fun onUserScreenOff(): Action = if (state == State.USER_VISIBLE) Action.POWER_OFF else Action.NONE

    /** userVisible=true 表示这次点亮是为了让用户用手机，而不是投屏结束后的恢复。 */
    @Synchronized
    fun onPowerOnResult(ok: Boolean, userVisible: Boolean) {
        if (!ok) return
        state = if (userVisible) State.USER_VISIBLE else State.IDLE
    }

    /** 投屏结束：只要物理屏是我们断电的，就必须点亮；并发退出时幂等去重，失败后允许重试。 */
    @Synchronized
    fun requestRestoreOnStop(): Action {
        if (state != State.PROJECTION_OFF || restoreInFlight) return Action.NONE
        restoreInFlight = true
        return Action.POWER_ON
    }

    @Synchronized
    fun onRestoreResult(ok: Boolean) {
        restoreInFlight = false
        if (ok) state = State.IDLE
    }

    /** 物理屏断电连续失败后，回退到旧的“锁屏真息屏”实验路径。 */
    @Synchronized
    fun fallbackToSystemSleep(): Boolean = state == State.IDLE && offAttempts >= maxOffAttempts
}
