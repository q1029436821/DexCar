package io.github.q1029436821.dexcar.carui

import android.app.Notification
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import io.github.q1029436821.dexcar.session.DexCarRepo

/**
 * 车机通知提示音。
 *
 * 车机音频链路只采集本机播放捕获（AudioPlaybackCapture）里的媒体流，系统通知音走系统
 * 通知通道，不会进入车机。这里在通知监听器收到新的提醒类通知时，由 DexCar 自己用
 * STREAM_MUSIC 播放一个很短的提示音：它属于本应用的媒体播放，会被同一条 PCM 采集链路
 * 送到车机，手机物理屏断电/锁屏时也能在车机上听到。
 */
internal object CarNotificationChime {
    private val main = Handler(Looper.getMainLooper())
    private val seen = LinkedHashMap<String, Long>(16, 0.75f, true)
    @Volatile private var lastPlayAtMs = 0L

    private val ignoredCategories = setOf(
        Notification.CATEGORY_CALL,
        Notification.CATEGORY_ALARM,
        Notification.CATEGORY_NAVIGATION,
        Notification.CATEGORY_SERVICE,
        Notification.CATEGORY_TRANSPORT,
        Notification.CATEGORY_PROGRESS,
        Notification.CATEGORY_SYSTEM,
    )
    private val ignoredPackages = setOf(
        "io.github.q1029436821.dexcar",
        "com.samsung.android.bixby.agent",
        "com.samsung.android.bixby.wakeup",
    )

    fun onPosted(sbn: StatusBarNotification?) {
        val n = sbn?.notification ?: return
        val pkg = sbn.packageName ?: return
        if (pkg in ignoredPackages) return
        if (n.flags and (Notification.FLAG_ONGOING_EVENT or Notification.FLAG_FOREGROUND_SERVICE or
                Notification.FLAG_GROUP_SUMMARY) != 0) return
        if (n.category in ignoredCategories) return
        if (!DexCarRepo.hasCurrentSession) return
        val key = sbn.key ?: pkg
        val stamp = if (sbn.postTime > 0) sbn.postTime else n.`when`
        synchronized(seen) {
            if (seen[key] == stamp) return
            seen[key] = stamp
            while (seen.size > 64) seen.remove(seen.keys.first())
        }
        val now = SystemClock.uptimeMillis()
        if (now - lastPlayAtMs < 800L) return
        lastPlayAtMs = now
        DexCarRepo.log("NOTIFY-CHIME: play pkg=$pkg cat=${n.category ?: "none"} stamp=$stamp")
        main.post {
            val tone = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 55) }.getOrNull() ?: return@post
            runCatching { tone.startTone(ToneGenerator.TONE_PROP_BEEP2, 160) }
            main.postDelayed({ runCatching { tone.release() } }, 280L)
        }
    }
}
