package io.github.q1029436821.dexcar.carui

/**
 * Content/input driven refresh pacing for the DeX virtual display output.
 *
 * The virtual display itself is fixed at creation time (Android virtual displays
 * cannot change their requested refresh rate live). This policy controls how
 * often frames are actually rendered to the encoder across a 1..120 fps range:
 * interaction or visible content changes keep the stream at [maxFps] (the cap
 * declared by the car, clamped to 1..120), while a static desktop drops to
 * [idleFps] (default 1 fps). The compositor still drains the display surface
 * every frame, so the virtual display is never back-pressured while idle.
 */
class AdaptiveRefreshPolicy(
    maxFps: Int,
    idleFps: Int = DEFAULT_IDLE_FPS,
    private val inputHoldMs: Long = DEFAULT_INPUT_HOLD_MS,
    private val contentHoldMs: Long = DEFAULT_CONTENT_HOLD_MS,
    val adaptive: Boolean = true,
) {
    init {
        require(maxFps in 1..120) { "maxFps must be in 1..120" }
        require(idleFps >= 1) { "idleFps must be positive" }
        require(inputHoldMs >= 0 && contentHoldMs >= 0) { "hold windows must be non-negative" }
    }

    private val idleFpsRequested: Int = idleFps
    private val ceilingFps: Int = maxFps
    @Volatile var maxFps: Int = maxFps
        private set

    /** Idle cadence is clamped by the active cap (important under thermal limits). */
    val idleFps: Int get() = if (adaptive) idleFpsRequested.coerceIn(1, maxFps) else maxFps

    private var lastInputAt: Long = Long.MIN_VALUE
    private var lastContentAt: Long = Long.MIN_VALUE
    private var observedActive: Boolean? = null
    private var observedFps: Int? = null

    @Synchronized fun noteInput(now: Long) {
        lastInputAt = now
    }

    @Synchronized fun noteContentChanged(now: Long) {
        lastContentAt = now
    }

    @Synchronized fun isActive(now: Long): Boolean {
        if (!adaptive) return true
        return recent(lastInputAt, now, inputHoldMs) || recent(lastContentAt, now, contentHoldMs)
    }

    @Synchronized fun targetFps(now: Long): Int = if (isActive(now)) maxFps else idleFps

    @Synchronized fun frameIntervalMs(now: Long): Long = (1000L / targetFps(now).coerceAtLeast(1)).coerceAtLeast(1L)

    /** Thermal/low-power caps change the active ceiling without losing the input/content hold timers. */
    @Synchronized fun updateMaxFps(now: Long, limit: Int): RefreshTransition? {
        require(limit in 1..120) { "maxFps must be in 1..120" }
        val clamped = limit.coerceIn(1, ceilingFps)
        if (clamped == maxFps) return null
        maxFps = clamped
        val active = isActive(now)
        val fps = targetFps(now)
        if (observedActive == active && observedFps == fps) return null
        val previous = observedActive
        observedActive = active
        observedFps = fps
        return if (previous == null) null else RefreshTransition(active = active, targetFps = fps, wokeFromIdle = !previous && active)
    }

    /** Emits a transition only when the active/idle state or target fps actually changes. */
    @Synchronized fun consumeTransition(now: Long): RefreshTransition? {
        val active = isActive(now)
        val fps = targetFps(now)
        if (observedActive == active && observedFps == fps) return null
        val previous = observedActive
        observedActive = active
        observedFps = fps
        if (previous == null) return null
        return RefreshTransition(active = active, targetFps = fps, wokeFromIdle = !previous && active)
    }

    private fun recent(at: Long, now: Long, windowMs: Long): Boolean =
        at != Long.MIN_VALUE && now >= at && now - at <= windowMs

    companion object {
        const val DEFAULT_IDLE_FPS = 1
        const val DEFAULT_INPUT_HOLD_MS = 1_200L
        const val DEFAULT_CONTENT_HOLD_MS = 900L
    }
}

data class RefreshTransition(
    val active: Boolean,
    val targetFps: Int,
    val wokeFromIdle: Boolean,
)
