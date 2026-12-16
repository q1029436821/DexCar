package io.github.q1029436821.dexcar

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.os.Build
import io.github.q1029436821.dexcar.core.RustCoreBridge
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.settings.SettingsStore

class DexCarApp : Application() {

    override fun onCreate() {
        super.onCreate()
        io.github.q1029436821.dexcar.iap2.Iap2PowerSource.init(this)
        io.github.q1029436821.dexcar.iap2.Iap2CommunicationsSource.init(this)
        io.github.q1029436821.dexcar.iap2.Iap2DeviceUuid.init(this)
        io.github.q1029436821.dexcar.iap2.WifiIap2Bridge.init(this)
        io.github.q1029436821.dexcar.iap2.Iap2MediaLibrary.init(this)
        SettingsStore.init(this)
        io.github.q1029436821.dexcar.carui.DexSettingsJournal.init(this)
        // 兼容已安装的临时排查版：恢复被禁用的组件，将旧停用状态迁移至自动连接开关。
        SettingsStore.migrateLegacyListeningMode(this)
        SettingsStore.dexNativeResolutionMigrated = true
        createNotificationChannel()
        // 会话总管：注入 ACL 唤醒 handler + Rust 回调监听（秒连链路的第一环）
        DexCarRepo.init(this)
        DexCarRepo.log("DEVICE-NAME: display=${io.github.q1029436821.dexcar.bluetooth.LocalDeviceName.snapshot()}（会话开始时读取，不修改系统蓝牙名）")
        if (SettingsStore.autoConnect) DexCarRepo.startAutomaticListening(this)
        // 触发 RustCoreBridge 类加载（loadLibrary + nativeInitLogger）。
        // 注意：这里绝不能再 setListener(null)——Repo 刚注册的监听会被清掉。
        RustCoreBridge.nativeIsRunning()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_LINK,
                getString(R.string.notification_channel_link),
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "车联会话前台服务通知"
                setShowBadge(false)
            }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    companion object {
        const val CHANNEL_LINK = "dexcar_link"
    }
}
