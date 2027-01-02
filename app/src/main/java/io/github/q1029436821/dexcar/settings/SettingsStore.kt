package io.github.q1029436821.dexcar.settings

import android.content.Context
import android.content.SharedPreferences
import io.github.q1029436821.dexcar.bluetooth.CarTargetPolicy
import io.github.q1029436821.dexcar.headunit.Hcp3Trial
import io.github.q1029436821.dexcar.net.PhoneIdentitySnapshot
import io.github.q1029436821.dexcar.yadea.YadeaSettings

internal data class CarWithDisplay(val width: Int, val height: Int, val maxFps: Int? = null, val hevcAllowed: Boolean? = null)

/** Keep the canonical CarLife name separate from the translated profile label shown for an unnamed receiver. */
internal data class PairedReceiver(val mac: String, val protocolName: String, val fallbackProfileId: String? = null) {
    val deviceName: String? get() = protocolName.takeIf { fallbackProfileId == null && it.isNotBlank() }

    fun displayName(profileLabel: (String) -> String?): String = fallbackProfileId?.let(profileLabel) ?: protocolName

    companion object {
        fun fromRecord(row: String): PairedReceiver? {
            val mac = row.substringBefore('|')
            if (io.github.q1029436821.dexcar.session.PairingEvidence.receiverKey(mac) == null) return null
            val fields = row.substringAfter('|', "").substringBeforeLast('|', "")
            // Legacy records have no provenance, even when their name matches a built-in profile.
            return PairedReceiver(mac, fields.substringBefore('|'), fields.substringAfter('|', "").ifEmpty { null })
        }
    }
}

/**
 * 设置仓库（SharedPreferences 落盘；UI 只依赖这里的默认值与键名）。
 * 与 UI 的契约：全部属性为 suspend-free 同步读，写入立即生效并广播 Flow。
 */
object SettingsStore {
    const val DEFAULT_VIDEO_WIDTH = 1920
    const val DEFAULT_VIDEO_HEIGHT = 1080


    @Volatile
    private var prefs: SharedPreferences? = null

    @Volatile
    private var appContext: Context? = null

    fun init(context: Context) {
        appContext = context.applicationContext
        io.github.q1029436821.dexcar.bluetooth.LocalDeviceName.init(context)
        if (prefs == null) {
            synchronized(this) {
                if (prefs == null) {
                    prefs = context.applicationContext.getSharedPreferences("dexcar_settings", Context.MODE_PRIVATE).also {
                        // Retired Wi-Fi experiments must not survive an upgrade as saved opt-ins.
                        if (it.contains("proactive_wifi_reconnect") || it.contains("proactive_wifi_session")) {
                            it.edit().remove("proactive_wifi_reconnect").remove("proactive_wifi_session").apply()
                        }
                    }
                }
            }
        }
    }

    private fun p(): SharedPreferences = requireNotNull(prefs) { "SettingsStore.init(context) 未调用" }

    private const val KEY_TARGET_MAC = "target_car_mac"
    private const val KEY_TARGET_NAME = "target_car_name"
    private const val KEY_AUTO_CONNECT = "auto_connect_on_bt"
    private const val KEY_COMPATIBILITY_CAFF = "compatibility_caff."
    private const val KEY_MANUAL_BT_MAC = "manual_bt_mac"
    private const val KEY_MANUAL_BT_MAC_EXPLICIT = "manual_bt_mac_explicit"
    private const val KEY_MANUAL_BT_MAC_SOURCE = "manual_bt_mac_source"
    private const val KEY_BMW_ID85_OBSERVED_HARDWARE_MAC = "bmw_id85_observed_hardware_mac"
    private const val KEY_HEAD_UNIT = "head_unit_profile"
    private const val KEY_REMOTE_PROFILES = "head_unit_remote_json"
    private const val KEY_REMOTE_PROFILES_AT = "head_unit_remote_at"
    private const val KEY_REMOTE_PROFILES_URL = "head_unit_remote_url"

    private const val KEY_WIDTH = "video_width"
    private const val KEY_HEIGHT = "video_height"
    private const val KEY_FPS = "video_fps"
    private const val KEY_KEEP_ALIVE_STATS = "keep_alive_stats"
    private const val KEY_DEBUG_LOG = "debug_log_enabled"
    private const val KEY_STABLE_DEVICE_ID = "stable_device_id"
    private const val KEY_DEGRADED_FIRST_CONNECT = "degraded_first_connect_done"
    private const val KEY_LAST_AIRPLAY_ENDPOINT = "last_airplay_endpoint"
    private const val KEY_PAIRING_IDENTITY = "pairing_identity"
    private const val KEY_PAIRED_CARS = "paired_cars"
    private const val KEY_BMW_ID85_PHONE_IDENTITY = "bmw_id85_phone_identity_"

    /** The retired manual target field could leave malformed addresses in existing installs. */
    val targetCarMac: String?
        get() = CarTargetPolicy.normalizeAddress(p().getString(KEY_TARGET_MAC, null))

    val targetCarName: String?
        get() = if (targetCarMac != null) p().getString(KEY_TARGET_NAME, null) else null

    fun setTargetCar(mac: String?, name: String?) {
        val target = CarTargetPolicy.normalizeAddress(mac)
        p().edit().putString(KEY_TARGET_MAC, target)
            .putString(KEY_TARGET_NAME, name?.takeIf { target != null && it.isNotBlank() })
            .apply()
    }

    /** 清理临时排查版留下的组件禁用；正式行为仅由 autoConnect 控制。 */
    fun migrateLegacyListeningMode(context: Context) {
        if (!p().contains("listening_disabled")) return
        if (p().getBoolean("listening_disabled", false)) autoConnect = false
        for (name in listOf(
            "io.github.q1029436821.dexcar.autowake.CarBluetoothReceiver",
            "io.github.q1029436821.dexcar.autowake.DexCarService",
        )) {
            context.packageManager.setComponentEnabledSetting(
                android.content.ComponentName(context.packageName, name),
                android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT,
                android.content.pm.PackageManager.DONT_KILL_APP,
            )
        }
        p().edit().remove("listening_disabled").apply()
    }

    val developerModeEnabled: Boolean
        get() = p().getBoolean("developer_mode_enabled", false)

    fun showDeveloperMenu() {
        if (developerMenuVisible) return
        p().edit().putBoolean("developer_mode_enabled", true).putBoolean("developer_menu_visible", true).apply()
        SettingsRevision.bump()
    }

    var developerMenuVisible: Boolean
        get() = developerModeEnabled && p().getBoolean("developer_menu_visible", true)
        set(value) {
            if (!developerModeEnabled || developerMenuVisible == value) return
            p().edit().putBoolean("developer_menu_visible", value).apply()
            SettingsRevision.bump()
        }

    var appThemeMode: AppThemeMode
        get() = AppThemeMode.fromValue(p().getString("app_theme_mode", null))
        set(value) {
            p().edit().putString("app_theme_mode", value.value).apply()
            SettingsRevision.bump()
        }

    /** Either the manual-stop deadline or an explicit notification pause, persisted across restarts. */
    var automaticPause: String
        get() = p().getString("automatic_connection_pause", "").orEmpty()
        set(value) = p().edit().putString("automatic_connection_pause", value).apply()

    val standbyPaused: Boolean
        get() = automaticPause == io.github.q1029436821.dexcar.session.AutomaticConnectionPause.UNTIL_RESUMED

    /** 默认开启，启动条件满足后开始监听。 */
    var autoConnect: Boolean
        get() = p().getBoolean(KEY_AUTO_CONNECT, true)
        set(v) = p().edit().putBoolean(KEY_AUTO_CONNECT, v).apply()

    internal fun compatibilityCaffEnabled(mac: String?): Boolean =
        io.github.q1029436821.dexcar.session.PairingEvidence.receiverKey(mac)?.let {
            p().getBoolean(KEY_COMPATIBILITY_CAFF + it, false)
        } ?: false

    internal fun setCompatibilityCaffEnabled(mac: String, enabled: Boolean) {
        val peer = io.github.q1029436821.dexcar.session.PairingEvidence.receiverKey(mac) ?: return
        val editor = p().edit()
        if (enabled) editor.putBoolean(KEY_COMPATIBILITY_CAFF + peer, true)
        else editor.remove(KEY_COMPATIBILITY_CAFF + peer)
        editor.apply()
        SettingsRevision.bump()
    }

    /** 实验：根据主屏使用权建立或释放视频通道。 */
    var screenResourceLifecycle: Boolean
        get() = p().getBoolean("screen_resource_lifecycle", false)
        set(v) = p().edit().putBoolean("screen_resource_lifecycle", v).apply()

    /** 选中的车机档案 id（见 `headunit/HeadUnitProfile.kt`）；默认宝马 iD8.5。 */
    var headUnitProfileId: String
        get() = p().getString(KEY_HEAD_UNIT, "bmw_id85") ?: "bmw_id85"
        set(v) = p().edit().putString(KEY_HEAD_UNIT, v).apply()

    var hcp3Trial: Hcp3Trial
        get() {
            val key = p().getString("audi_hcp3_trial", null)
            return Hcp3Trial.entries.firstOrNull { it.name == key } ?: Hcp3Trial.AUTO
        }
        set(v) = p().edit().putString("audi_hcp3_trial", v.name).apply()

    /**
     * 远程车机档案（GitHub 下发的 JSON 原文）。空 = 只用内置档案。
     *
     * 存原文而不是解析结果：格式升级时不用管旧数据，解析失败也只是回落到内置表。
     */
    var remoteHeadUnitProfilesJson: String
        get() = p().getString(KEY_REMOTE_PROFILES, "") ?: ""
        set(v) = p().edit().putString(KEY_REMOTE_PROFILES, v).apply()

    /** 上次成功拉取远程档案的时间戳（0 = 从未拉过），设置页显示「x 分钟前」。 */
    var remoteProfilesFetchedAt: Long
        get() = p().getLong(KEY_REMOTE_PROFILES_AT, 0L)
        set(v) = p().edit().putLong(KEY_REMOTE_PROFILES_AT, v).apply()

    /** 远程档案下载地址（可指向镜像/私有分支）；空 = 用内置默认地址。 */
    var remoteProfilesUrl: String

        get() = p().getString(KEY_REMOTE_PROFILES_URL, "") ?: ""
        set(v) = p().edit().putString(KEY_REMOTE_PROFILES_URL, v).apply()

    /**
     * 上次**连接成功**的 AirPlay 端点，格式 `host:port|ssid`（ssid 可为空）。
     *
     * 为什么要记：宝马专用 CarPlay 盒子实测（docs/NEGOTIATION-GAPS.md §14）——
     * 它能稳定连上，是因为**直接连记住的 IP:端口**，连接时根本不做发现。
     * 所以：连成功一次就存下来，下次同一热点直接试它（连通即用，失败再走发现）。
     */
    var lastAirplayEndpoint: String
        get() = p().getString(KEY_LAST_AIRPLAY_ENDPOINT, "") ?: ""
        set(v) = p().edit().putString(KEY_LAST_AIRPLAY_ENDPOINT, v).apply()

    /** Known Wi-Fi/receiver associations survive an expired AirPlay IP/port. No passwords. */
    var knownCarNetworks: Set<String>
        get() = p().getStringSet("known_car_networks", emptySet())?.toSet().orEmpty()
        set(value) = p().edit().putStringSet("known_car_networks", value).apply()

    fun rememberCarNetwork(ssid: String, mac: String) {
        if (ssid.isBlank() || io.github.q1029436821.dexcar.session.PairingEvidence.receiverKey(mac) == null) return
        knownCarNetworks = knownCarNetworks + "$ssid|${mac.uppercase(java.util.Locale.ROOT)}"
    }

    internal fun toyotaLibraryRoute(peer: String): String? =
        io.github.q1029436821.dexcar.session.PairingEvidence.receiverKey(peer)?.let { p().getString("toyota_library_route.$it", null) }

    internal fun rememberToyotaLibraryRoute(peer: String, route: String) {
        val key = io.github.q1029436821.dexcar.session.PairingEvidence.receiverKey(peer) ?: return
        p().edit().putString("toyota_library_route.$key", route).apply()
    }

    internal fun carHotspotBssid(receiver: String?, ssid: String): String? = carHotspotAp(receiver, ssid)?.bssid

    internal fun carHotspotAp(receiver: String?, ssid: String): io.github.q1029436821.dexcar.net.CarWifiApMemory.AccessPoint? {
        val key = io.github.q1029436821.dexcar.net.CarWifiApMemory.key(receiver, ssid) ?: return null
        return io.github.q1029436821.dexcar.net.CarWifiApMemory.decode(p().getString(key, null))
    }

    internal fun fullScanChannel(receiver: String, ssid: String): Int? {
        val key = io.github.q1029436821.dexcar.net.CarWifiApMemory.key(receiver, ssid) ?: return null
        return p().getInt("$key.full_scan_channel", 0).takeIf { it > 0 }
    }

    internal fun rememberFullScanChannel(receiver: String, ssid: String, channel: Int) {
        val key = io.github.q1029436821.dexcar.net.CarWifiApMemory.key(receiver, ssid) ?: return
        p().edit().putInt("$key.full_scan_channel", channel).apply()
    }

    internal fun rememberCarHotspotAp(receiver: String, ssid: String, ap: io.github.q1029436821.dexcar.net.CarWifiApMemory.AccessPoint) {
        val key = io.github.q1029436821.dexcar.net.CarWifiApMemory.key(receiver, ssid) ?: return
        val previous = carHotspotAp(receiver, ssid)
        if (ap.frequency == null && previous?.bssid == ap.bssid && previous.frequency != null) return
        p().edit().putString(key, io.github.q1029436821.dexcar.net.CarWifiApMemory.encode(ap)).apply()
    }

    /**
     * 配对身份（AirPlay pair-setup 的长期身份）**备份**，格式与 `controller_identity.txt` 相同：
     * `pairingId hex私钥`。
     *
     * 为什么要有备份：车机记住的是这条配对的 pairingId + 公钥。身份文件一旦丢失
     * （进程崩溃时写盘失败、清理缓存、升级覆盖），我们会重新生成一对新密钥，
     * 车机就认为「这是台新设备」——现象正是「第二次上车连不上、只有两边删配对才能恢复」。
     */
    var pairingIdentityBackup: String
        get() = p().getString(KEY_PAIRING_IDENTITY, "") ?: ""
        set(v) = p().edit().putString(KEY_PAIRING_IDENTITY, v).apply()

    /**
     * 成功配对过的车机记录：`MAC|名称|时间戳`，无真实名称时使用 `MAC|协议兜底名|档案ID|时间戳`。
     *
     * 用途：设置页「目标车机」的已配对设备列表里给这些车机打「已配对」标记——
     * 蓝牙已配对 ≠ CarPlay 配对成功过（后者才需要本机保存的 AirPlay 身份）。
     * 由 [markCarPaired] 在会话进入 connected 时写入，最多保留 12 条。
     */
    var pairedCars: Set<String>
        get() = p().getStringSet(KEY_PAIRED_CARS, emptySet())?.toSet().orEmpty()
        private set(v) = p().edit().putStringSet(KEY_PAIRED_CARS, v).apply()

    /** 记录一台"配对成功过"的车机（同 MAC 覆盖，保留最近 12 台）。 */
    @Synchronized fun markCarPaired(mac: String, name: String, fallbackProfileId: String? = null) {
        val m = mac.trim().uppercase()
        if (m.isEmpty() || !m.contains(':')) return
        val history = pairedCars
        val priorDeviceName = if (fallbackProfileId == null) null else history
            .firstOrNull { it.substringBefore('|').equals(m, ignoreCase = true) }
            ?.let(PairedReceiver::fromRecord)?.deviceName
        val safeName = (priorDeviceName ?: name).replace('|', '/').ifBlank { "车机" }.take(48)
        val profileField = fallbackProfileId?.takeIf { priorDeviceName == null }?.let { "|$it" }.orEmpty()
        val now = System.currentTimeMillis()
        val kept = history.filterNot { it.substringBefore('|').equals(m, ignoreCase = true) }
        pairedCars = (kept + "$m|$safeName$profileField|$now")
            .sortedByDescending { it.substringAfterLast('|').toLongOrNull() ?: 0L }
            .take(12)
            .toSet()
    }

    /** 这台车机是否曾经配对成功过。 */
    fun isCarPaired(mac: String): Boolean {
        val m = mac.trim()
        if (m.isEmpty()) return false
        return pairedCars.any { it.substringBefore('|').equals(m, ignoreCase = true) }
    }

    @Synchronized internal fun confirmedId85PhoneIdentity(receiver: String?): ConfirmedPhoneMac? {
        val key = io.github.q1029436821.dexcar.session.PairingEvidence.receiverKey(receiver) ?: return null
        if (receiver == null || !isCarPaired(receiver)) return null
        val preference = KEY_BMW_ID85_PHONE_IDENTITY + key
        val address = PhoneIdentitySnapshot.normalize(p().getString(preference, null)) ?: return null
        // Keep the original address readable by older releases. Evidence applies only to that exact address.
        val fields = p().getString("$preference.evidence", null)?.split('|')
        if (fields == null || fields.size != 3 || fields[0] != address)
            return ConfirmedPhoneMac(address, PhoneMacSource.HISTORY, false)
        return ConfirmedPhoneMac(address, PhoneMacSource.stored(fields[1]), fields[2] == "true")
    }

    @Synchronized internal fun rememberConfirmedId85PhoneIdentity(
        receiver: String, address: String, source: PhoneMacSource, controllerMatched: Boolean,
    ): Boolean {
        val key = io.github.q1029436821.dexcar.session.PairingEvidence.receiverKey(receiver) ?: return false
        val value = PhoneIdentitySnapshot.normalize(address) ?: return false
        if (!isCarPaired(receiver)) return false
        val previous = confirmedId85PhoneIdentity(receiver)?.takeIf { it.address == value }
        val record = ConfirmedPhoneMac(value,
            if (source == PhoneMacSource.HISTORY && previous != null) previous.source else source,
            controllerMatched || previous?.controllerMatched == true)
        if (previous == record) return false
        val preference = KEY_BMW_ID85_PHONE_IDENTITY + key
        p().edit().putString(preference, value)
            .putString("$preference.evidence", "$value|${record.source.name}|${record.controllerMatched}").apply()
        return true
    }

    /** 记录的配对时间（毫秒；没有记录返回 null）。 */
    fun pairedCarAt(mac: String): Long? {
        val m = mac.trim()
        val hit = pairedCars.firstOrNull { it.substringBefore('|').equals(m, ignoreCase = true) } ?: return null
        return hit.substringAfterLast('|').toLongOrNull()
    }

    fun receiverPairingIdentityBackup(key: String): String =
        p().getString("${KEY_PAIRING_IDENTITY}_$key", "").orEmpty()

    fun saveReceiverPairingIdentityBackup(key: String, value: String) {
        p().edit().putString("${KEY_PAIRING_IDENTITY}_$key", value).apply()
    }

    @Synchronized fun forgetAllCarPairings() {
        val editor = p().edit().remove(KEY_PAIRING_IDENTITY).remove(KEY_PAIRED_CARS)
            .remove(KEY_LAST_AIRPLAY_ENDPOINT).remove("known_car_networks")
        p().all.keys.filter {
            it.startsWith("${KEY_PAIRING_IDENTITY}_bt_") || it.startsWith(KEY_BMW_ID85_PHONE_IDENTITY) ||
                it.startsWith("toyota_library_route.") ||
                it.startsWith(KEY_COMPATIBILITY_CAFF)
        }.forEach { editor.remove(it) }
        editor.apply()
    }

    /** Preserve the shared phone identity and all other cars' records. Target selection is
     * cleared separately by the session owner after file cleanup succeeds. */
    @Synchronized fun forgetCarPairing(mac: String) {
        val key = requireNotNull(io.github.q1029436821.dexcar.session.PairingEvidence.receiverKey(mac))
        p().edit()
            .putStringSet(KEY_PAIRED_CARS, io.github.q1029436821.dexcar.session.PairingResetRecords.pairedCars(pairedCars, mac))
            .putStringSet("known_car_networks", io.github.q1029436821.dexcar.session.PairingResetRecords.networks(knownCarNetworks, mac))
            .remove("${KEY_PAIRING_IDENTITY}_$key")
            .remove(KEY_BMW_ID85_PHONE_IDENTITY + key)
            .remove(KEY_COMPATIBILITY_CAFF + key)
            .remove("${KEY_BMW_ID85_PHONE_IDENTITY}$key.evidence")
            .remove("toyota_library_route.$key")
            .apply()
    }
    /**
     * 自动分辨率：默认开启。开启时优先使用车机 `/info` 声明的画布（本次会话）或上次成功连接的画布，
     * 都没有才回退 1920×1080。关闭后使用用户显式选择的 [videoWidth] / [videoHeight]。
     * 不同车机屏幕尺寸差异很大，不再把任何单一车型的分辨率写死为全局默认。
     */
    val dexAutoResolution: Boolean
        get() = true

    /** 屏幕推送分辨率：始终跟随车机声明/上次成功画布，不再保留固定档位。 */
    var videoWidth: Int
        get() = lastReceiverViewport?.first ?: DEFAULT_VIDEO_WIDTH
        set(_) = Unit

    var videoHeight: Int
        get() = lastReceiverViewport?.second ?: DEFAULT_VIDEO_HEIGHT
        set(_) = Unit

    /**
     * 702：M11PRO 是 1280×720 的 9 寸屏。旧版默认 1080P/1440P 会被车机按 1:1
     * 裁掉右边和下边，表现为界面巨大、触摸坐标对不上；这里只迁移一次。
     */
    var dexNativeResolutionMigrated: Boolean
        get() = p().getBoolean("dex_native_resolution_migrated", false)
        set(v) = p().edit().putBoolean("dex_native_resolution_migrated", v).apply()

    var videoCodec: String
        get() = VideoCodecPolicy.storedPreference(p().getString("video_codec", null))
        set(v) = p().edit().putString("video_codec", if (v == "hevc") "hevc" else "h264").apply()

    val videoCapabilities = VideoSessionCapabilities()
    val preferredVideoCodec: VideoCodec
        get() = VideoCodecPolicy.preferred(videoCodec, videoCapabilities.hevcAllowed)

    @Volatile var receiverMaxFps: Int? = null
    @Volatile var receiverViewport: Pair<Int, Int>? = null

    /**
     * 上一轮车机声明过的画布，落盘保存。
     *
     * [receiverViewport] 只活在进程内，重启后为空，预热就退回 1920x1080：车机按 720p 开面，
     * 编码器却按 1080p 起，实车表现为十分钟内反复掉线且手机发热。这里把它持久化，供预热兜底。
     */
    var lastReceiverViewport: Pair<Int, Int>?
        get() {
            val w = p().getInt("last_receiver_width", 0)
            val h = p().getInt("last_receiver_height", 0)
            return if (w in 320..8192 && h in 240..8192) w to h else null
        }
        set(value) = p().edit()
            .putInt("last_receiver_width", value?.first ?: 0)
            .putInt("last_receiver_height", value?.second ?: 0)
            .apply()

    /** CarWith prewarm uses the last display declaration of this receiver. */
    internal fun carWithDisplay(receiver: String?): CarWithDisplay? {
        if (receiver.isNullOrBlank()) return null
        return readCarWithDisplay(p().all, receiver)
    }

    /** Display history for an identified receiver when the current profile has no declaration. */
    internal fun unambiguousReceiverDisplay(receiverKey: String): CarWithDisplay? {
        val values = p().all
        return values.keys.asSequence()
            .filter { it.startsWith("carwith_canvas_width_") && it.endsWith(":$receiverKey") }
            .mapNotNull { readCarWithDisplay(values, it.removePrefix("carwith_canvas_width_")) }
            .distinct().singleOrNull()
    }

    private fun readCarWithDisplay(values: Map<String, *>, receiver: String): CarWithDisplay? {
        val width = values["carwith_canvas_width_$receiver"] as? Int ?: return null
        val height = values["carwith_canvas_height_$receiver"] as? Int ?: return null
        if (width !in 2..8192 || height !in 2..8192) return null
        val maxFps = (values["carwith_canvas_max_fps_$receiver"] as? Int)?.takeIf { it > 0 }
        return CarWithDisplay(width, height, maxFps, values["carwith_canvas_hevc_$receiver"] as? Boolean)
    }

    internal fun rememberReceiverHevc(receiver: String) {
        p().edit().putBoolean("carwith_canvas_hevc_$receiver", true).apply()
    }

    internal fun rememberCarWithDisplay(receiver: String, width: Int, height: Int, maxFps: Int?) {
        if (receiver.isBlank() || width !in 2..8192 || height !in 2..8192) return
        val fpsKey = "carwith_canvas_max_fps_$receiver"
        val edit = p().edit()
            .putInt("carwith_canvas_width_$receiver", width)
            .putInt("carwith_canvas_height_$receiver", height)
        if (maxFps != null && maxFps > 0) edit.putInt(fpsKey, maxFps) else edit.remove(fpsKey)
        edit.apply()
    }

    val encodingPlan: VideoEncodingPlan
        get() {
            // 有 /info 时用它；没有 /info 才回退设置。编码画布与引擎必须同源，
            // 但最终比例要跟车机实际 viewport 一致，否则接收端会横向压缩。
            val viewport = receiverViewport ?: (videoWidth to videoHeight)
            return VideoEncodingPlan.fit(viewport.first, viewport.second, videoFps).withReceiverMaxFps(receiverMaxFps)
        }

    var videoFps: Int
        get() = p().getInt(KEY_FPS, VideoEncodingPlan.DEFAULT_FPS)
        set(v) = p().edit().putInt(KEY_FPS, v.coerceIn(20, 60)).apply()

    /**
     * 常态低功耗模式：正常温度下也把 DeX 活跃帧率上限压到 20FPS，
     * 静止时继续降到空闲帧率，触摸操作时临时恢复到 20FPS。
     */
    var lowPowerVideo: Boolean
        get() = p().getBoolean("video_low_power", false)
        set(v) = p().edit().putBoolean("video_low_power", v).apply()

    /**
     * 锁屏真息屏：默认关闭（实验性）。开启后锁屏时不再持有 FULL_WAKE_LOCK、不再 WAKEUP
     * 点亮物理屏；但本机 S24+ / One UI 8.5 实测真正 Doze 会把 VirtualDisplay 限流到 1fps
     * 甚至停流，所以默认保持原锁屏保活，需实测时可在设置中手动开启（实时生效）。
     */
    var lockScreenOff: Boolean
        get() = p().getBoolean("lock_screen_off", false)
        set(v) = p().edit().putBoolean("lock_screen_off", v).apply()

    /**
     * DeX 投屏期间临时放大的系统字体倍率：0f 表示跟随手机原值，不修改。
     * 720p 虚拟屏固定 170dpi（保住 600dp 平板布局）时，三星原生桌面小组件和
     * 网易云桌面歌词仍偏小；连接期间把 system font_scale 调到该倍率，断开后
     * 由 DexSettingsJournal 自动还原用户原值。默认 1.3（相对手机会被放大 30%）。
     */
    var dexFontScale: Float
        get() = p().getFloat("dex_font_scale", 1.3f).let { if (it in 1.0f..1.6f) it else 0f }
        set(v) = p().edit().putFloat("dex_font_scale", if (v in 1.0f..1.6f) v else 0f).apply()

    /** 写入系统 font_scale 的稳定文本（避免 1.3f 变成 1.299999952）；0f 返回 null 表示不改。 */
    fun dexFontScaleSetting(): String? {
        val v = dexFontScale
        if (v <= 0f) return null
        return String.format(java.util.Locale.US, "%.2f", v).trimEnd('0').trimEnd('.')
    }

    /**
     * DeX 稳态帧率上限：默认 30FPS（恒定输出，编码发热更低、单帧码率更充足），
     * 可在设置中切到 60FPS 高刷；仍会被车机声明的 receiverMaxFps 夹住。
     */
    var dexFpsCap: Int
        get() = p().getInt("dex_fps_cap", io.github.q1029436821.dexcar.carui.DexStreamPolicy.DEFAULT_STEADY_FPS)
            .let { if (it >= 60) 60 else 30 }
        set(v) = p().edit().putInt("dex_fps_cap", if (v >= 60) 60 else 30).apply()

    /**
     * DeX 专用刷新率上限。120 表示“自适应上限 120”：内容静止时虚拟屏可以不出帧，
     * 滑动/动画时最多到 120；实际还会被车机声明的 receiverMaxFps 夹住。
     * 30/60 是固定档，方便发热或链路不稳定时降级。
     */
    val dexRefresh: Int
        get() = 120

    /**
     * DeX 会话当前活跃帧率。与 CarUiCaster 建屏/编码以及 engineConfigJson 使用同一公式，
     * 保证虚拟屏 refresh、MediaCodec 目标帧率与 Rust 引擎请求帧率一致。
     */
    val dexStreamFps: Int
        get() = io.github.q1029436821.dexcar.carui.DexStreamPolicy.dexActiveFps(
            dexRefresh, receiverMaxFps, lowPowerVideo, dexFpsCap,
        )


    internal var projectionTarget: ProjectionTarget
        get() = if (p().getString("projection_target", null) == "yadea") ProjectionTarget.Yadea else ProjectionTarget.CarPlay
        set(value) = p().edit().putString("projection_target", value.key).apply()

    internal val yadea = YadeaSettings(::p)

    /**
     * 672 轻量版保留三星 WLAN CarLife+，并新增 Samsung DeX 实验源。
     * 只允许这两个值，避免旧版本残留的 carwith/self_draw 把引擎带回已移除的 UI。
     */
    var carSource: String
        get() = p().getString("car_source", "system_carlife")
            ?.takeIf { it == "system_carlife" || it == "dex" } ?: "system_carlife"
        set(v) {
            p().edit().putString("car_source", if (v == "dex") "dex" else "system_carlife").apply()
        }

    val carSourceSelected: Boolean get() = true

    /** 是否 CarWith 模式。 */
    val carWithMode: Boolean get() = carSource == "carwith"
    val systemCarLifeMode: Boolean get() = carSource == "system_carlife"
    val dexMode: Boolean get() = carSource == "dex"

    /**
     * DeX 连接成功后自动打开的地图：off（默认关闭）、amap（高德地图）或 baidu（百度地图）。
     * 兼容 0.3.0.24 的旧布尔键 dex_auto_map（开启时迁移为百度地图），之后以新键为准。
     */
    var dexAutoMapApp: String
        get() {
            val prefs = p()
            val stored = prefs.getString("dex_auto_map_app", null)
            if (stored != null) return if (stored == "amap" || stored == "baidu") stored else "off"
            return if (prefs.getBoolean("dex_auto_map", false)) "baidu" else "off"
        }
        set(value) = p().edit().putString(
            "dex_auto_map_app",
            if (value == "amap" || value == "baidu") value else "off",
        ).apply()

    val carLifeMode: Boolean get() = io.github.q1029436821.dexcar.session.CarLifeSourcePolicy.isGateway(carSource)

    var carRingtone: Boolean
        get() = p().getBoolean("car_ringtone", true)
        set(value) = p().edit().putBoolean("car_ringtone", value).apply()

    // Existing CarWith/Car+ users keep automatic map output. System CarLife+ is opt-in.
    var carWithInstrumentMap: Boolean
        get() = p().getBoolean("carwith_instrument_map", true)
        set(value) = p().edit().putBoolean("carwith_instrument_map", value).apply()

    var systemCarLifeInstrumentMap: Boolean
        get() = p().getBoolean("system_carlife_instrument_map", false)
        set(value) = p().edit().putBoolean("system_carlife_instrument_map", value).apply()

    var systemCarLifeCallAudio: Boolean
        get() = p().getBoolean("system_carlife_call_audio", false)
        set(value) = p().edit().putBoolean("system_carlife_call_audio", value).apply()

    // Default-on for full DeX CarPlay sessions; upgrades that previously wrote false keep their choice.
    var selfCallAudio: Boolean
        get() = p().getBoolean("bmw_id85_self_call_audio", true)
        set(value) = p().edit().putBoolean("bmw_id85_self_call_audio", value).apply()

    // The retired self-rendered speech experiment also gates incoming native callbacks.
    val carVoiceRecognition: Boolean get() = false

    var audioCodec: String
        // 2027-01-02 真车诊断：M11PRO 上 AAC(type102) 协商成功且车机反馈样本推进但扬声器无声，临时强制 PCM 验证。
        get() = if (headUnitProfileId == "mrkoo_m11pro") "pcm"
            else p().getString("audio_codec", null)?.takeIf { it in setOf("auto", "pcm", "aac") } ?: "auto"
        set(v) { p().edit().putString("audio_codec", v.takeIf { it in setOf("auto", "pcm", "aac") } ?: "auto").apply() }

    var independentNavigationAudio: Boolean
        get() = p().getBoolean("independent_navigation_audio", false)
        set(value) = p().edit().putBoolean("independent_navigation_audio", value).apply()

    /** 车机 /info 声明 keepAliveSendStatsAsBody 时置 true（屏幕 keepAlive 带统计体）。 */
    var keepAliveStats: Boolean
        get() = p().getBoolean(KEY_KEEP_ALIVE_STATS, false)
        set(v) = p().edit().putBoolean(KEY_KEEP_ALIVE_STATS, v).apply()

    /** 调试日志记录开关（诊断页切换；关=暂停写入环形缓冲）。 */
    var debugLogEnabled: Boolean
        get() = p().getBoolean(KEY_DEBUG_LOG, false)
        set(v) = p().edit().putBoolean(KEY_DEBUG_LOG, v).apply()

    /**
     * 无 Shizuku 时用的稳定 deviceID（首次生成后持久化，格式仿 MAC）。
     *
     * Android 11+ 把本机真实蓝牙 MAC 锁死（无 root/Shizuku 拿不到）。AirPlay 会话级
     * SETUP 的 deviceID、iAP2 0x4300/0x4E0E 的传输标识都要它。
     */
    @get:Synchronized val stableDeviceId: String
        get() {
            p().getString(KEY_STABLE_DEVICE_ID, null)?.let { return it }
            // 首次生成：本地管理位置位(0x02) + 单播位清零，规避与真实 MAC 撞车
            val bytes = ByteArray(6).also { java.security.SecureRandom().nextBytes(it) }
            bytes[0] = ((bytes[0].toInt() and 0xFC) or 0x02).toByte()
            val mac = bytes.joinToString(":") { "%02X".format(it) }
            p().edit().putString(KEY_STABLE_DEVICE_ID, mac).apply()
            return mac
        }

    internal val savedPhoneMac = SavedPhoneMac(
        read = { manualBtMac },
        writeExplicit = { value ->
            p().edit().putString(KEY_MANUAL_BT_MAC, value)
                .putBoolean(KEY_MANUAL_BT_MAC_EXPLICIT, value != null)
                .remove(KEY_MANUAL_BT_MAC_SOURCE).remove(KEY_BMW_ID85_OBSERVED_HARDWARE_MAC).apply()
            SettingsRevision.bump()
        },
        readSelection = { address, revision ->
            val prefs = p()
            // Keep pre-flag manual priority without treating old addresses as verified.
            val explicit = prefs.getBoolean(KEY_MANUAL_BT_MAC_EXPLICIT, true)
            val evidence = prefs.getString(KEY_MANUAL_BT_MAC_SOURCE, null)
            val source = when {
                explicit && prefs.contains(KEY_MANUAL_BT_MAC_EXPLICIT) -> PhoneMacSource.EXPLICIT
                evidence != null && evidence.substringBefore('|') == address -> PhoneMacSource.stored(evidence.substringAfter('|'))
                else -> PhoneMacSource.HISTORY
            }
            SavedPhoneMac.Selection(address, revision, explicit, source)
        },
        writeAutomatic = { value, source ->
            p().edit().putString(KEY_MANUAL_BT_MAC, value).putBoolean(KEY_MANUAL_BT_MAC_EXPLICIT, false)
                .putString(KEY_MANUAL_BT_MAC_SOURCE, "$value|${source.name}").apply()
            SettingsRevision.bump()
        },
    )

    internal val id85ObservedHardwareMac: String?
        get() = PhoneIdentitySnapshot.normalize(p().getString(KEY_BMW_ID85_OBSERVED_HARDWARE_MAC, null))

    internal fun rememberId85ObservedHardwareMac(ticket: Long, address: String): Boolean {
        val value = PhoneIdentitySnapshot.normalize(address) ?: return false
        return savedPhoneMac.rememberForRevision(ticket) {
            val observationChanged = id85ObservedHardwareMac != value
            if (observationChanged)
                p().edit().putString(KEY_BMW_ID85_OBSERVED_HARDWARE_MAC, value).apply()
            savedPhoneMac.remember(ticket, value, PhoneMacSource.HARDWARE) || observationChanged
        }
    }

    var manualBtMac: String?
        get() = PhoneIdentitySnapshot.normalize(p().getString(KEY_MANUAL_BT_MAC, null))
        set(v) {
            savedPhoneMac.edit(v)
        }

    /** 手动 MAC 是否已设置（UI 用来显示"手动/自动"）。 */
    val hasManualBtMac: Boolean
        get() = manualBtMac != null

    /**
     * 无 Shizuku 降级模式下，是否已完成过一次「前台首连」（系统确认框已批准）。
     */
    var degradedFirstConnectDone: Boolean
        get() = p().getBoolean(KEY_DEGRADED_FIRST_CONNECT, false)
        set(v) = p().edit().putBoolean(KEY_DEGRADED_FIRST_CONNECT, v).apply()

    /**
     * 引擎配置 JSON（Rust `EngineConfig::from_json` 消费）。
     *
     * 现在只有 CarPlay 一条链路：屏幕内容由本机自绘界面自采自编，通过
     * `nativePushVideoFrame` 推进引擎；音频同样由本机采集后推入。
     */
    fun engineConfigJson(
        carIp: String,
        airplayPort: Int,
        deviceBluetoothMac: String,
        identityPath: String,
        width: Int = videoWidth,
        height: Int = videoHeight,
        receiverBluetoothMac: String? = null,
        carWithSource: Boolean = carLifeMode,
        receiverModel: String? = null,
        headUnitProfile: io.github.q1029436821.dexcar.headunit.HeadUnitProfile,
        systemCarLifeSource: Boolean = systemCarLifeMode,
        systemCarLifeCallAudio: Boolean = false,
        selfCallAudio: Boolean = false,
        bondedReceiverName: String? = null,
        m2proCanLearn: Boolean = false,
    ): String {
        fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
        // 触摸兜底空间：车机档案若给了 touchDisplay 就用它；否则用设置里的
        // 屏幕推送分辨率（与视频编码一致）。真车 /info 有尺寸时仍优先 /info。
        val profile = headUnitProfile.connectionPolicy()
        val selectedProfileId = profile.id
        val m2ProHandoff = io.github.q1029436821.dexcar.headunit.ReceiverCompatibility.useM2ProHandoff(
            selectedProfileId, bondedReceiverName,
        )
        val profileTouch = profile.touchDisplay
        val fallbackW = width.coerceAtLeast(2) / 2 * 2
        val fallbackH = height.coerceAtLeast(2) / 2 * 2
        val (tdW, tdH) = profileTouch
            ?.split('x', 'X')
            ?.takeIf { it.size == 2 }
            ?.let { (it[0].toIntOrNull() ?: 0) to (it[1].toIntOrNull() ?: 0) }
            ?.takeIf { it.first > 0 && it.second > 0 }
            ?: (fallbackW to fallbackH)
        val streamFps = if (dexMode && !carWithSource) dexStreamFps else videoFps
        val plan = VideoEncodingPlan.fit(
            (receiverViewport?.first ?: width),
            (receiverViewport?.second ?: height),
            streamFps,
        )
        // 自适应：编码画布直接使用按车机声明/设置拟合出的 plan，不再对特定车型强制 1280×720。
        val outputW = plan.width
        val outputH = plan.height
        return buildString {
            append("{")
            append("\"device_id\":\"").append(esc(deviceBluetoothMac)).append("\",")
            append("\"device_name\":").append(org.json.JSONObject.quote(io.github.q1029436821.dexcar.bluetooth.LocalDeviceName.snapshot())).append(",")
            append("\"car_ip\":\"").append(esc(carIp)).append("\",")
            append("\"airplay_port\":").append(airplayPort).append(",")
            append("\"head_unit_profile\":").append(org.json.JSONObject.quote(profile.protocolProfileId)).append(",")
            if (headUnitProfile.id == io.github.q1029436821.dexcar.headunit.HeadUnitProfiles.BMW_ID85.id) {
                append("\"bmw_id85_siri_prewarm\":true,")
            }
            if (!carWithSource && selfCallAudio) append("\"self_call_audio\":true,")
            if (profile.mbuxMediaCompat && !receiverModel.isNullOrBlank()) {
                append("\"receiver_model\":").append(org.json.JSONObject.quote(receiverModel)).append(",")
            }
            // CarWith 模式：视频/音频源改由本机 CarLife（CarWith）提供（2026-11-03）
            append("\"carlife_source\":").append(if (carWithSource) "true" else "false").append(",")
            append("\"system_carlife_source\":").append(carWithSource && systemCarLifeSource).append(",")
            if (carWithSource && !systemCarLifeSource) {
                VideoHardwareCapabilities.carWithProvisionalSourceMaxEdge?.let {
                    append("\"carwith_source_max_edge\":").append(it).append(",")
                }
            }
            if (carWithSource && systemCarLifeSource) {
                append("\"system_carlife_call_audio\":").append(systemCarLifeCallAudio).append(",")
                io.github.q1029436821.dexcar.session.CarLifeSourcePolicy.huIdentity(receiverBluetoothMac,targetCarMac,targetCarName,pairedCars)?.let { hu ->
                    append("\"hu_bt_address\":").append(org.json.JSONObject.quote(hu.address)).append(",")
                    append("\"hu_bt_name\":").append(org.json.JSONObject.quote(hu.name)).append(",")
                    append("\"hu_manufacturer\":\"DexCar\",\"hu_model\":\"DexCar HU\",")
                }
            }
            append("\"mbux_screen_bootstrap\":").append(profile.mbuxScreenBootstrap).append(",")
            append("\"id9_screen_bootstrap\":").append(profile.id9ScreenBootstrap).append(",")
            append("\"nbt_audio_first\":").append(profile.nbtAudioFirst).append(",")
            append("\"mbux_media_compat\":").append(profile.mbuxMediaCompat).append(",")
            append("\"screen_resource_lifecycle\":").append(if (profile.screenResourceLifecycleEnabled(screenResourceLifecycle)) "true" else "false").append(",")
            append("\"width\":").append(outputW).append(",")
            append("\"height\":").append(outputH).append(",")
            append("\"touch_display_w\":").append(tdW).append(",")
            append("\"touch_display_h\":").append(tdH).append(",")
            append("\"fps\":").append(plan.fps).append(",")
            append("\"enable_audio\":").append(profile.airplayAudioEnabled).append(",")
            // Public CarLife+ keeps its phone microphone, as in the reference.
            // The existing Xiaomi car-microphone bridge remains unchanged.
            append("\"carwith_microphone\":").append(profile.airplayAudioEnabled && carWithSource && !systemCarLifeSource).append(",")
            append("\"video_codec\":\"").append(VideoCodecPolicy.forHardware(videoCodec, VideoHardwareCapabilities.hevcEncoderAvailable)).append("\",")
            append("\"bmw_capabilities\":").append(profile.protocolProfileId.startsWith("bmw_")).append(",")
            append("\"audio_codec\":\"").append(audioCodec).append("\",")
            append("\"independent_navigation_audio\":").append(independentNavigationAudio).append(",")
            append("\"self_microphone_asr\":").append(profile.airplayAudioEnabled && carVoiceRecognition && !carWithSource).append(",")
            append("\"keep_alive_stats\":").append(keepAliveStats).append(",")
            append("\"request_receiver_stats\":").append(debugLogEnabled).append(",")
            append("\"bmw_box_bootstrap\":").append(io.github.q1029436821.dexcar.headunit.ReceiverCompatibility.useBmwBootstrap(
                selectedProfileId, io.github.q1029436821.dexcar.iap2.Iap2Peer.softwareIdentityFor(receiverBluetoothMac))).append(",")
            append("\"skip_bluetooth_handoff\":").append(profile.skipBluetoothHandoff).append(",")
            append("\"request_wireless_handoff\":").append(profile.requestWirelessHandoff).append(",")
            append("\"force_canvas\":").append(profile.requestHighQualityCanvas).append(",")
            append("\"output_clamp_w\":0,")
            append("\"output_clamp_h\":0,")
            if (m2ProHandoff) {
                append("\"m2pro_bluetooth_handoff\":true,")
                append("\"m2pro_can_learn\":").append(m2proCanLearn).append(",")
            }
            append("\"desktop_receiver\":").append(io.github.q1029436821.dexcar.headunit.ReceiverCompatibility.isDesktopReceiver(
                selectedProfileId, io.github.q1029436821.dexcar.iap2.Iap2Peer.softwareIdentityFor(receiverBluetoothMac))).append(",")
            append("\"identity_path\":\"").append(esc(identityPath)).append("\"")
            io.github.q1029436821.dexcar.session.PairingEvidence.receiverKey(receiverBluetoothMac)?.let {
                append(",\"receiver_id\":\"").append(it).append("\"")
                append(",\"receiver_previously_connected\":").append(isCarPaired(receiverBluetoothMac.orEmpty()))
            }
            append("}")
        }
    }
}
