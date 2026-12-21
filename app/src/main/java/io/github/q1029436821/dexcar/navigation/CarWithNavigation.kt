package io.github.q1029436821.dexcar.navigation

import android.os.SystemClock
import io.github.q1029436821.dexcar.core.CarWithInstrumentMap
import io.github.q1029436821.dexcar.core.StatusStrings
import io.github.q1029436821.dexcar.session.DexCarRepo
import org.json.JSONObject

/** Each nativeStart gets a fresh token, including retries within one Android connection attempt. */
internal object CarWithNavigation {
    private val state = CarWithNavigationState()
    private var nextLogAt = 0L

    fun prepareConfig(json: String): String {
        val token = HudSourceWrites.publish {
            CarWithInstrumentMap.invalidate()
            state.begin()
        }
        return JSONObject(json).put("carwith_navigation_token", token)
            .put("carwith_navigation_enabled", DexCarRepo.carWithHudNavigationAllowed).toString()
    }

    fun clear() = HudSourceWrites.publish {
        CarWithInstrumentMap.invalidate()
        state.clear()
    }

    fun receive(sourceToken: Long, json: String) {
        if (!state.accepts(sourceToken)) return
        if (json == "{\"reset\":true}") {
            if (HudSourceWrites.publish { state.reset(sourceToken, CarWithInstrumentMap::invalidate) }) DexCarRepo.log("HUD: CarWith route=source_reset")
            return
        }
        val update = if (DexCarRepo.carWithHudNavigationAllowed && json != "null") runCatching {
            require(json.length <= 2048)
            val n = JSONObject(json)
            val action = n.getInt("action")
            val cue = CarWithCueMapper.map(action,
                if (n.isNull("turn")) null else n.getInt("turn"),
                if (n.isNull("distance")) null else n.getLong("distance"), n.getString("road"))
            Triple(action, cue, n.optLong("replaySampledAt").takeIf { n.has("replaySampledAt") })
        }.getOrNull() else null
        var transition: CarWithNavigationState.Transition? = null
        val loggedCue = HudSourceWrites.publish {
            if (!DexCarRepo.carWithHudNavigationAllowed) {
                state.reset(sourceToken)
                return@publish null
            }
            val cue = update?.second
            val now = SystemClock.elapsedRealtime()
            if (!state.update(sourceToken, cue, now, startsRoute = update?.first == 1,
                    replaySampledAt = update?.third) { transition = it } ||
                cue == null || now < nextLogAt) return@publish null
            nextLogAt = now + 10_000
            cue
        }
        transition?.let { DexCarRepo.log("HUD: CarWith route=${it.name.lowercase()}") }
        loggedCue?.let { cue ->
            DexCarRepo.log("HUD: CarWith结构化导航 state=${cue.state} maneuver=${cue.maneuver} distance=${cue.distanceMeters}m（不记录道路文本）")
        }
    }

    fun snapshot(forHud: Boolean = false): NavigationCue? = if (DexCarRepo.carWithHudNavigationAllowed) {
        val now = SystemClock.elapsedRealtime()
        val useLinkTrip = DexCarRepo.carLifeLinkTripAllowed
        val continuity = DexCarRepo.carWithBmwHudTripContinuityAllowed
        val cue = if (DexCarRepo.carPlusLinkTripAllowed) {
            state.carPlusSnapshot(now, AmapLinkNavigation.carPlusTrip(now, forHud), continuity)
        } else {
            state.snapshot(now, if (useLinkTrip) AmapLinkNavigation.clusterRoute(now, forHud) else null, continuity)
        }
        cue?.copy(usesMatchedTrip = useLinkTrip)
    } else null

    fun ownedRouteGeneration(): Long? = state.ownedRouteGeneration(SystemClock.elapsedRealtime())
}

internal object CarWithCueMapper {
    // CarLife TurnKind and CP maneuver types are DIFFERENT enums. Unknowns have no arrow.
    private val turns = mapOf(
        1 to NavigationTurn.STRAIGHT, 2 to NavigationTurn.SLIGHT_RIGHT, 3 to NavigationTurn.RIGHT,
        4 to NavigationTurn.SHARP_RIGHT, 5 to NavigationTurn.UTURN, 6 to NavigationTurn.SHARP_LEFT,
        7 to NavigationTurn.LEFT, 8 to NavigationTurn.SLIGHT_LEFT,
        9 to NavigationTurn.ROUNDABOUT_ENTER, 10 to NavigationTurn.ROUNDABOUT_EXIT,
        11 to NavigationTurn.KEEP_LEFT, 12 to NavigationTurn.KEEP_RIGHT,
        23 to NavigationTurn.START, 24 to NavigationTurn.DESTINATION,
    )

    fun map(action: Int, turn: Int?, distance: Long?, road: String): NavigationCue? {
        if (action !in 1..3 || turn != null && turn !in 0..255 ||
            distance != null && distance !in 0..Int.MAX_VALUE.toLong() || road.encodeToByteArray().size > 512) return null
        // Action 3 means stop/hide, which may be cancellation rather than arrival.
        if (action == 3) return NavigationCue("", null, null, state = 0, sourceName = "CarWith")
        if (turn == null) return null
        val mapped = turns[turn]
        val nextRoad = road.replace('\u0000', ' ').trim().take(100)
        val instruction = listOfNotNull(mapped?.canonical, nextRoad.takeIf(String::isNotEmpty)).joinToString(" ")
        return NavigationCue(instruction, mapped?.wireType, distance,
            nextRoad = nextRoad, sourceName = "CarWith", generatedTurnLabel = mapped?.label)
    }
}

internal object NavigationSources {
    // A debug test drive never owns the projected map or a live route.
    internal val preview = java.util.concurrent.atomic.AtomicReference<((Long) -> NavigationCue?)?>()

    fun snapshot(): NavigationCue? {
        // Local map guidance must survive when a receiver has no HUD subscription/support.
        if (!DexCarRepo.hudNavigationAllowed) return null
        val simulation = if (io.github.q1029436821.dexcar.BuildConfig.DEBUG) preview.get() else null
        val live = when {
            DexCarRepo.dexHudNavigationAllowed -> {
                // 完整 DeX 桌面可随时切换地图：高德/百度/Google 的通知源各自带时间戳，取最新一条；
                // 没有通知提示时再回退到高德车联 Link 的结构化路线数据。
                val now = SystemClock.elapsedRealtime()
                val latest = listOfNotNull(
                    AmapNavigation.timedSnapshot(now),
                    BaiduNavigation.timedSnapshot(now),
                    GoogleNavigation.timedSnapshot(now),
                ).maxByOrNull { it.updatedAt }
                latest?.cue ?: AmapLinkNavigation.hudSnapshot(now, AmapNavigation.clusterRoute(now))
            }
            DexCarRepo.carWithHudNavigationAllowed -> CarWithNavigation.snapshot(forHud = true)
            DexCarRepo.googleHudNavigationAllowed -> GoogleNavigation.snapshot()
            else -> {
                val now = SystemClock.elapsedRealtime()
                AmapLinkNavigation.hudSnapshot(now, AmapNavigation.clusterRoute(now))
            }
        }
        val cue = if (simulation == null) live else {
            val simulated = if (live == null && ownedRouteGeneration() == null)
                simulation(SystemClock.elapsedRealtime()) else null
            if (simulated == null) preview.compareAndSet(simulation, null)
            live ?: simulated
        } ?: return null
        val resources = DexCarRepo.applicationResources ?: return cue
        return cue.withDisplayInstruction(StatusStrings(resources::getString))
    }

    fun ownedRouteGeneration(): Long? {
        if (!DexCarRepo.hudNavigationAllowed) return null
        if (DexCarRepo.googleHudNavigationAllowed && !DexCarRepo.dexHudNavigationAllowed) return null
        val now = SystemClock.elapsedRealtime()
        if (DexCarRepo.carWithHudNavigationAllowed) return CarWithNavigation.ownedRouteGeneration()
        // 通知型导航（高德/百度/Google 通知）没有 Link 路线代次，只继承高德车联 Link 的路线代次。
        return AmapLinkNavigation.ownedRouteGeneration(now, AmapNavigation.clusterRoute(now))
    }

    fun clear() {
        if (io.github.q1029436821.dexcar.BuildConfig.DEBUG) HudSourceWrites.publish { preview.set(null) }
        AmapNavigation.clear()
        GoogleNavigation.clear()
        BaiduNavigation.clear()
        AmapLinkNavigation.clear()
        CarWithNavigation.clear()
        AmapLinkProbe.stop()
    }
}
