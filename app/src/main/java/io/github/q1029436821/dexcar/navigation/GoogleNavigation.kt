package io.github.q1029436821.dexcar.navigation

import android.app.Notification
import android.content.Context
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import io.github.q1029436821.dexcar.carui.MapProvider
import io.github.q1029436821.dexcar.session.DexCarRepo

/** HUD-only input from Google Maps' ongoing navigation notification. */
internal object GoogleNavigation {
    private const val MAX_AGE_MS = 90_000L
    private val store = NavigationCueStore(MAX_AGE_MS)
    private val packageName get() = MapProvider.GOOGLE.packageName

    fun activeSnapshot(context: Context, notifications: Array<StatusBarNotification>) {
        val generation = store.generation()
        notifications.filter { it.packageName == packageName }
            .sortedByDescending { it.postTime }.forEach { update(context, it, generation, fromSnapshot = true) }
        HudSourceWrites.publish { store.finishActiveSnapshot(generation) }
    }

    fun posted(context: Context, item: StatusBarNotification) =
        update(context, item, store.generation(), fromSnapshot = false)

    private fun update(context: Context, item: StatusBarNotification, generation: Long, fromSnapshot: Boolean) {
        if (item.packageName != packageName || !DexCarRepo.googleHudNavigationAllowed) return
        val notification = item.notification
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val age = System.currentTimeMillis() - item.postTime
        if (age !in 0..MAX_AGE_MS) return
        val texts = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT,
            Notification.EXTRA_SUB_TEXT, Notification.EXTRA_SUMMARY_TEXT)
            .mapNotNull { notification.extras.getCharSequence(it)?.toString() } +
            notification.extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES).orEmpty().map { it.toString() }
        val posted = item.postTime / 1000
        val cue = if (item.isOngoing && notification.category == Notification.CATEGORY_NAVIGATION) {
            GoogleNotificationParser.parse(texts + layoutTexts(context, notification), posted)
        } else null
        val now = SystemClock.elapsedRealtime()
        HudSourceWrites.publish {
            if (!DexCarRepo.googleHudNavigationAllowed || generation != store.generation()) return@publish
            if (cue == null) store.remove(item.key, item.postTime, now)
            else if (!fromSnapshot || !store.restoreActiveNotification(generation, item.key, cue, item.postTime, now)) {
                store.put(generation, item.key, cue, now - age, item.postTime)
            }
        }
    }

    @Suppress("DEPRECATION") // Google Maps publishes the expanded navigation summary as RemoteViews.
    private fun layoutTexts(context: Context, notification: Notification): List<String> {
        val layout = notification.bigContentView ?: notification.contentView ?: return emptyList()
        return runCatching {
            val root = layout.apply(context, FrameLayout(context))
            val pending = ArrayDeque<View>().apply { add(root) }
            buildList {
                repeat(64) {
                    val view = pending.removeFirstOrNull() ?: return@buildList
                    if (view.visibility != View.VISIBLE) return@repeat
                    if (view is TextView) add(view.text.toString())
                    if (view is ViewGroup) repeat(minOf(view.childCount, 64)) { pending.add(view.getChildAt(it)) }
                }
            }
        }.getOrDefault(emptyList())
    }

    fun removed(item: StatusBarNotification) {
        if (item.packageName == packageName) {
            HudSourceWrites.publish { store.remove(item.key, item.postTime, SystemClock.elapsedRealtime()) }
        }
    }

    fun snapshot(): NavigationCue? = timedSnapshot()?.cue

    fun timedSnapshot(now: Long = SystemClock.elapsedRealtime()): TimedNavigationCue? {
        if (!DexCarRepo.googleHudNavigationAllowed) return null
        val observation = store.clusterRoute(now)
        val cue = observation.cue?.copy(routeGeneration = observation.routeGeneration) ?: return null
        return store.timedSnapshot(now)?.copy(cue = cue)
    }

    fun listenerDisconnected() { HudSourceWrites.publish { store.disconnectListener() } }
    fun clear() { HudSourceWrites.publish { store.clear() } }
}
