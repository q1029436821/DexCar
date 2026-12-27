package io.github.q1029436821.dexcar.carui

import android.os.Handler
import android.os.HandlerThread

/**
 * 30Hz 主动出帧泵。
 *
 * One UI 9 的 DeX 虚拟屏在画面静止时只按约 10Hz 更新，车机接收端会因帧间隔过大在几秒内断开。
 * 合成器存在期间按 33ms 调一次 [DexWallpaperCompositor.requestRender]，把最新一帧重新合成到
 * 编码器输入；静止画面重复帧很小，不会明显抬高码率，但能把输出稳定在 30fps。
 */
object DexFramePump {
    private const val FRAME_INTERVAL_MS = 33L
    private const val IDLE_POLL_MS = 100L

    @Volatile
    private var started = false

    @Synchronized
    fun ensureStarted() {
        if (started) return
        started = true
        val thread = HandlerThread("dex-frame-pump").apply { start() }
        val handler = Handler(thread.looper)
        val tick = object : Runnable {
            override fun run() {
                val active = DexWallpaperCompositor.active
                if (active != null) active.requestRender()
                handler.postDelayed(this, if (active != null) FRAME_INTERVAL_MS else IDLE_POLL_MS)
            }
        }
        handler.postDelayed(tick, IDLE_POLL_MS)
    }
}
