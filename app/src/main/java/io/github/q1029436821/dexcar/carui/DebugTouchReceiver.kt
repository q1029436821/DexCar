package io.github.q1029436821.dexcar.carui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import io.github.q1029436821.dexcar.session.DexCarRepo

/**
 * 仅限 shell（android.permission.DUMP）使用的车机触摸诊断入口。
 *
 * 车机真实触摸从无线 CarPlay 通道进入 Rust 引擎，再到 CarUiCaster.CastTouchListener；
 * `adb shell input -d <displayId>` 只会打到虚拟屏底层的原生 DeX 窗口，绕过自建任务栏、
 * 锁屏补位栏、应用抽屉与标题栏逻辑。本 Receiver 把合成的 DOWN/UP 直接送进同一
 * handleDexFrame 链路，便于无人工介入做真车路径回归测试。
 */
class DebugTouchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        if (intent.getBooleanExtra("dumpFrame", false)) {
            val out = java.io.File(context.getExternalFilesDir(null), "composite_dump.png")
            DexWallpaperCompositor.active?.dumpCompositeFrame(out.absolutePath)
            DexCarRepo.log("DEX-DIAG: dump_frame requested path=${out.absolutePath} active=${DexWallpaperCompositor.active != null}")
        }
        val x = intent.getIntExtra("x", -1)
        val y = intent.getIntExtra("y", -1)
        if (x < 0 || y < 0) {
            DexCarRepo.log("DEX-DIAG: debug_touch ignored invalid x=$x y=$y")
            return
        }
        val tap = intent.getBooleanExtra("tap", false)
        if (tap) {
            val down = CarUiCaster.debugInjectTouch(MotionEvent.ACTION_DOWN, x, y)
            Handler(Looper.getMainLooper()).postDelayed({
                val up = CarUiCaster.debugInjectTouch(MotionEvent.ACTION_UP, x, y)
                DexCarRepo.log("DEX-DIAG: debug_tap x=$x y=$y down=$down up=$up")
            }, intent.getLongExtra("durationMs", 70L).coerceIn(20L, 1_500L))
            return
        }
        val action = intent.getIntExtra("action", -1)
        if (action < 0) {
            DexCarRepo.log("DEX-DIAG: debug_touch ignored missing action/tap x=$x y=$y")
            return
        }
        val accepted = CarUiCaster.debugInjectTouch(action, x, y)
        DexCarRepo.log("DEX-DIAG: debug_touch action=$action x=$x y=$y accepted=$accepted")
    }

    companion object {
        const val ACTION = "io.github.q1029436821.dexcar.DEBUG_CAR_TOUCH"
    }
}
