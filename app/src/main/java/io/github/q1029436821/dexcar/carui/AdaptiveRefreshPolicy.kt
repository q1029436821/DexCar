package io.github.q1029436821.dexcar.carui

/**
 * 编码器实际输出帧率是否明显超过本次请求的上限（说明热/低功耗降帧在 HAL 上没生效）。
 * 旧阈值 `requested * 1.35 + 2.0` 在 24fps 时高达 34.4fps，实测 29~30fps 被误判为有效；
 * 收紧到 `requested + max(2, 12%)`：24→26.9、20→22.4、10→12，既容忍测量抖动又能及时发现降帧无效。
 */
internal fun fpsCapIneffective(requestedFps: Int, actualFps: Double): Boolean =
    requestedFps > 0 && actualFps > 0.0 && actualFps > requestedFps + maxOf(2.0, requestedFps * 0.12)

/**
 * Content/input driven refresh pacing for the DeX virtual display output.
 *
 * The virtual display itself is fixed at creation time (Android virtual displays
 * cannot change their requested refresh rate live). This policy controls how
 * often frames are actually rendered to the encoder: interaction or visible
 * content changes keep the stream at [maxFps] (the active cap, e.g. 30 fps),
 * while a genuinely static screen drops to [idleFps] (default 10 fps).
 *
 * To avoid the encoder being flipped between active and idle every few
 * milliseconds when a single last frame or stale input event lands just after
 * the previous transition, dropping to idle requires:
 *  - all input/content holds to have expired,
 *  - an additional continuous-idle confirmation window, and
 *  - a minimum cooldown since the last active boost.
 *
 * Waking up from idle is always immediate. The compositor still drains the
 * display surface every frame, so the virtual display is never back-pressured
 * while idle.
 */
class AdaptiveRefreshPolicy(
    maxFps: Int,
    idleFps: Int = DEFAULT_IDLE_FPS,
    private val inputHoldMs: Long = DEFAULT_INPUT_HOLD_MS,
    private val contentHoldMs: Long = DEFAULT_CONTENT_HOLD_MS,
    private val idleConfirmMs: Long = DEFAULT_IDLE_CONFIRM_MS,
    private val downgradeCooldownMs: Long = DEFAULT_DOWNGRADE_COOLDOWN_MS,
    val adaptive: Boolean = true,
) {
    init {
        require(maxFps in 1..120) { "maxFps must be in 1..120" }
        require(idleFps >= 1) { "idleFps must be positive" }
        require(inputHoldMs >= 0 && contentHoldMs >= 0) { "hold windows must be non-negative" }
        require(idleConfirmMs >= 0 && downgradeCooldownMs >= 0) { "hysteresis windows must be non-negative" }
    }

    private val idleFpsRequested: Int = idleFps
    private val ceilingFps: Int = maxFps
    @Volatile var maxFps: Int = maxFps
        private set

    /** Idle cadence is clamped by the active cap (important under thermal limits). */
    val idleFps: Int get() = if (adaptive) idleFpsRequested.coerceIn(1, maxFps) else maxFps

    private var lastInputAt: Long = Long.MIN_VALUE
    private var lastContentAt: Long = Long.MIN_VALUE
    /** Current target fps while adaptive; changes are rate-limited downward by the cooldown window. */
    private var currentTargetFps: Int = maxFps
    /** Uptime of the last target change; MIN_VALUE means it has never changed since creation. */
    private var lastTargetChangeAt: Long = Long.MIN_VALUE
    private var observedActive: Boolean? = null
    private var observedFps: Int? = null

    @Synchronized fun noteInput(now: Long) {
        lastInputAt = now
        boostIfIdle(now)
    }

    @Synchronized fun noteContentChanged(now: Long) {
        lastContentAt = now
        boostIfIdle(now)
    }

    /** True while input/content is inside its short hold window (raw activity, not hysteresis). */
    @Synchronized fun isActive(now: Long): Boolean {
        if (!adaptive) return true
        return recent(lastInputAt, now, inputHoldMs) || recent(lastContentAt, now, contentHoldMs)
    }

    @Synchronized fun targetFps(now: Long): Int {
        if (!adaptive) return maxFps
        if (isActive(now)) {
            if (currentTargetFps != maxFps) {
                currentTargetFps = maxFps
                lastTargetChangeAt = now
            }
            return currentTargetFps
        }
        if (currentTargetFps > maxFps) {
            currentTargetFps = maxFps
            lastTargetChangeAt = now
        }
        if (currentTargetFps == maxFps) {
            // Idle confirmation starts only after every hold window has expired, so the
            // screen has to remain continuously static before the cadence is lowered.
            val holdEnd = maxOf(
                if (lastInputAt == Long.MIN_VALUE) Long.MIN_VALUE else lastInputAt + inputHoldMs,
                if (lastContentAt == Long.MIN_VALUE) Long.MIN_VALUE else lastContentAt + contentHoldMs,
            )
            val quietFor = if (holdEnd == Long.MIN_VALUE) Long.MAX_VALUE
            else (now - holdEnd).coerceAtLeast(0L)
            val cooldownOk = lastTargetChangeAt == Long.MIN_VALUE ||
                now - lastTargetChangeAt >= downgradeCooldownMs
            if (quietFor >= idleConfirmMs && cooldownOk) {
                currentTargetFps = idleFps
                lastTargetChangeAt = now
            }
        }
        return currentTargetFps.coerceIn(1, maxFps)
    }

    @Synchronized fun frameIntervalMs(now: Long): Long = (1000L / targetFps(now).coerceAtLeast(1)).coerceAtLeast(1L)

    /** Active caps (low-power / screen-resource changes) change the ceiling without losing input/content hold timers. */
    @Synchronized fun updateMaxFps(now: Long, limit: Int): RefreshTransition? {
        require(limit in 1..120) { "maxFps must be in 1..120" }
        val clamped = limit.coerceIn(1, ceilingFps)
        if (clamped == maxFps) return null
        val previousMax = maxFps
        maxFps = clamped
        when {
            !adaptive -> currentTargetFps = maxFps
            isActive(now) -> {
                if (currentTargetFps != maxFps) {
                    currentTargetFps = maxFps
                    lastTargetChangeAt = now
                }
            }
            currentTargetFps > maxFps -> {
                currentTargetFps = idleFps
                lastTargetChangeAt = now
            }
            // 上限调升且当前仍停在旧活跃上限时，不能把旧上限留在中间值；
            // 真正处于 idle 的目标（低于旧上限）则保持不动，不能因为改上限被唤醒。
            currentTargetFps < maxFps && currentTargetFps >= previousMax -> {
                currentTargetFps = maxFps
                lastTargetChangeAt = now
            }
        }
        return recordObserved(now)
    }

    /** Emits a transition only when the active/idle target or target fps actually changes. */
    @Synchronized fun consumeTransition(now: Long): RefreshTransition? = recordObserved(now)

    private fun recordObserved(now: Long): RefreshTransition? {
        val fps = targetFps(now)
        val active = !adaptive || fps >= maxFps
        if (observedActive == active && observedFps == fps) return null
        val previous = observedActive
        observedActive = active
        observedFps = fps
        if (previous == null) return null
        return RefreshTransition(active = active, targetFps = fps, wokeFromIdle = !previous && active)
    }

    private fun boostIfIdle(now: Long) {
        if (adaptive && currentTargetFps != maxFps) {
            currentTargetFps = maxFps
            lastTargetChangeAt = now
        }
    }

    private fun recent(at: Long, now: Long, windowMs: Long): Boolean =
        at != Long.MIN_VALUE && now >= at && now - at <= windowMs

    companion object {
        const val DEFAULT_IDLE_FPS = 10
        const val DEFAULT_INPUT_HOLD_MS = 2_000L
        const val DEFAULT_CONTENT_HOLD_MS = 1_200L
        const val DEFAULT_IDLE_CONFIRM_MS = 1_200L
        const val DEFAULT_DOWNGRADE_COOLDOWN_MS = 1_800L
    }
}

data class RefreshTransition(
    val active: Boolean,
    val targetFps: Int,
    val wokeFromIdle: Boolean,
)
