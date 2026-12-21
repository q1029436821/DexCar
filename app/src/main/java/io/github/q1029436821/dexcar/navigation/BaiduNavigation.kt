package io.github.q1029436821.dexcar.navigation

import android.app.Notification
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import io.github.q1029436821.dexcar.carui.MapProvider
import io.github.q1029436821.dexcar.session.DexCarRepo

/**
 * HUD-only input from Baidu Maps' ongoing navigation notification.
 *
 * 完整 DeX 模式下百度地图在手机侧照常运行，这里只读取系统通知使用权已经允许的导航通知，
 * 把转向/距离解析成结构化导航提示交给 iAP2 / CarPlay 仪表与 HUD。
 * 不绑定百度私有服务、不读取道路文本日志、不改变手机侧地图界面。
 */
internal object BaiduNavigation {
    private const val MAX_AGE_MS = 90_000L
    private val store = NavigationCueStore(MAX_AGE_MS)
    private val packageName get() = MapProvider.BAIDU.packageName
    private var reportedUnsupported = false
    private var nextLogAt = 0L

    fun posted(item: StatusBarNotification) =
        update(item, store.generation(), fromActiveSnapshot = false)

    fun activeSnapshot(notifications: Array<StatusBarNotification>) {
        val generation = store.generation()
        notifications.asSequence().filter { it.packageName == packageName }
            .sortedByDescending { it.postTime }
            .forEach { update(it, generation, fromActiveSnapshot = true) }
        HudSourceWrites.publish { store.finishActiveSnapshot(generation) }
    }

    private fun update(item: StatusBarNotification, generation: Long, fromActiveSnapshot: Boolean) {
        if (item.packageName != packageName) return
        if (!DexCarRepo.baiduHudNavigationAllowed) { clear(); return }
        val notification = item.notification
        if (notification.flags and Notification.FLAG_GROUP_SUMMARY != 0) return
        val age = (System.currentTimeMillis() - item.postTime).coerceAtLeast(0)
        if (age > MAX_AGE_MS) return
        val extras = notification.extras
        val texts = listOf(Notification.EXTRA_TITLE, Notification.EXTRA_TEXT, Notification.EXTRA_BIG_TEXT,
            Notification.EXTRA_SUB_TEXT, Notification.EXTRA_SUMMARY_TEXT)
            .mapNotNull { extras.getCharSequence(it)?.toString() } +
            extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES).orEmpty().map { it.toString() }
        val canGuide = item.isOngoing && notification.category != Notification.CATEGORY_PROMO &&
            notification.category != Notification.CATEGORY_RECOMMENDATION
        val notice = AmapNotificationParser.parseNotice(texts, canGuide, item.postTime / 1000)
        val cue = notice.cue
        val now = SystemClock.elapsedRealtime()
        val accepted = HudSourceWrites.publish {
            store.applyAmapNotice(generation, item.key, item.postTime, now - age, now, notice,
                fromActiveSnapshot, scope = null)
        }
        if (cue == null) {
            if (!notice.warningOnly && !reportedUnsupported) {
                reportedUnsupported = true
                DexCarRepo.log("HUD: 百度地图通知没有可识别的导航提示；不推断转向/距离（需通知使用权与导航通知）")
            }
            return
        }
        if (!accepted) return
        reportedUnsupported = false
        if (now >= nextLogAt) {
            nextLogAt = now + 10_000
            DexCarRepo.log("HUD: 百度地图通知更新 state=${cue.state} maneuver=${cue.maneuver} distance=${cue.distanceMeters}m（不记录道路文本）")
        }
    }

    fun removed(item: StatusBarNotification) {
        if (item.packageName == packageName) {
            HudSourceWrites.publish { store.remove(item.key, item.postTime, SystemClock.elapsedRealtime()) }
        }
    }

    fun snapshot(): NavigationCue? = timedSnapshot()?.cue

    fun timedSnapshot(now: Long = SystemClock.elapsedRealtime()): TimedNavigationCue? {
        if (!DexCarRepo.baiduHudNavigationAllowed) return null
        return store.timedSnapshot(now)
    }

    fun listenerDisconnected() { HudSourceWrites.publish { store.disconnectListener() } }
    fun clear() { HudSourceWrites.publish { store.clear() } }
}
