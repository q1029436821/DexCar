package io.github.q1029436821.dexcar.carui

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock

/**
 * 读取充电状态与电池温度（ACTION_BATTERY_CHANGED sticky 广播）。
 * 最多 2 秒读一次，避免主循环每 500ms 都去解析 sticky Intent。
 */
internal object BatteryThermalState {
    private const val CACHE_MS = 2_000L

    @Volatile private var lastReadAt = 0L
    @Volatile private var cached = ThermalGuardContext()

    fun read(context: Context): ThermalGuardContext {
        val now = SystemClock.elapsedRealtime()
        if (now - lastReadAt in 0 until CACHE_MS) return cached
        val value = runCatching {
            val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            parse(intent)
        }.getOrDefault(ThermalGuardContext())
        cached = value
        lastReadAt = now
        return value
    }

    internal fun parse(intent: Intent?): ThermalGuardContext {
        if (intent == null) return ThermalGuardContext()
        val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
        val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
            status == BatteryManager.BATTERY_STATUS_FULL ||
            (plugged != 0 && status != BatteryManager.BATTERY_STATUS_DISCHARGING)
        val deciC = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
        // 部分模拟器/异常 ROM 返回 0 或离谱值，过滤掉避免误触发温控。
        val tempC = if (deciC in 100..700) deciC / 10f else null
        return ThermalGuardContext(charging = charging, batteryTempC = tempC)
    }
}
