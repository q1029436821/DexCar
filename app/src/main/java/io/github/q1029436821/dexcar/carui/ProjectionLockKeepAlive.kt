package io.github.q1029436821.dexcar.carui

/**
 * 锁屏/息屏保活策略：车机投影运行期间，手机可以留在安全锁屏上，但系统框架必须保持
 * interactive，虚拟屏才不会掉进 DOZE/DOZE_SUSPEND。
 *
 * 关键约束：
 * - 不绕过安全锁屏（不尝试密码/图案，也不调用 dismiss-keyguard 处理安全锁屏）；
 * - 每次熄屏事件都唤醒框架一次，之后如果熄屏/非 interactive 反复出现，按固定间隔重试；
 * - 屏幕本来就亮着且虚拟屏处于 ON 时不打扰用户。
 */
internal class ProjectionLockKeepAlive(
    private val retryIntervalMs: Long = 1_200L,
) {
    private var lastWakeAt = Long.MIN_VALUE
    private var lastScreenCycle = Long.MIN_VALUE

    fun shouldWake(
        now: Long,
        screenCycle: Long,
        screenOffEvent: Boolean,
        running: Boolean,
        mainAlive: Boolean,
        interactive: Boolean?,
        displayAwake: Boolean,
    ): Boolean {
        if (!running || !mainAlive) return false
        // 已经亮屏且虚拟屏醒着：即使又收到一条 SCREEN_OFF 广播（常见于我们自己
        // WAKEUP 后滞后到达的旧广播），也不能再次发送 WAKEUP；否则会打断刚隐藏的
        // 锁屏并造成每轮自动息屏都“黑屏→亮屏→再息屏”的循环。
        if (interactive == true && displayAwake) return false
        if (screenOffEvent && screenCycle != lastScreenCycle) return true
        return lastWakeAt == Long.MIN_VALUE || now - lastWakeAt >= retryIntervalMs
    }

    fun noteWake(now: Long, screenCycle: Long, screenOffEvent: Boolean) {
        lastWakeAt = now
        if (screenOffEvent) lastScreenCycle = screenCycle
    }

    fun reset() {
        lastWakeAt = Long.MIN_VALUE
        lastScreenCycle = Long.MIN_VALUE
    }
}