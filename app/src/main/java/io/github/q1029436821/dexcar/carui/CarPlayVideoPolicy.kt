package io.github.q1029436821.dexcar.carui

/**
 * CarPlay 原生侧资源联动：车机通过 iAP2 主屏资源授权收回屏幕时，Rust 侧已经停止发送视频帧，
 * 手机侧同时把编码器的目标帧率降到最低档，避免 DeX 虚拟屏在不可见时继续以 30fps 消耗 CPU/电量。
 * 资源重新授予后立即恢复原计划帧率，不重建虚拟屏、不打断 DeX 任务与音频。
 */
internal object CarPlayVideoPolicy {
    const val SCREEN_RELEASED_FPS = 5

    fun encoderFpsCap(baseCap: Int, screenOwned: Boolean?): Int {
        val base = baseCap.coerceAtLeast(1)
        return if (screenOwned == false) minOf(base, SCREEN_RELEASED_FPS) else base
    }
}
