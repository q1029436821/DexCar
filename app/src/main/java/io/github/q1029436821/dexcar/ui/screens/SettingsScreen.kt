package io.github.q1029436821.dexcar.ui.screens

import android.content.Intent
import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.q1029436821.dexcar.BuildConfig
import io.github.q1029436821.dexcar.R
import io.github.q1029436821.dexcar.core.SessionSnapshot
import io.github.q1029436821.dexcar.carui.CarUiSettings
import io.github.q1029436821.dexcar.headunit.ElectricVehicleProfile
import io.github.q1029436821.dexcar.headunit.HeadUnitProfiles
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.session.StartupReadiness
import io.github.q1029436821.dexcar.settings.AppThemeMode
import io.github.q1029436821.dexcar.settings.SettingsRevision
import io.github.q1029436821.dexcar.settings.SettingsStore
import io.github.q1029436821.dexcar.ui.components.AdaptiveChoiceGroup
import io.github.q1029436821.dexcar.ui.components.CapsuleButton
import io.github.q1029436821.dexcar.ui.components.CarBrandBadge
import io.github.q1029436821.dexcar.ui.components.GlassPanel
import io.github.q1029436821.dexcar.ui.components.InfoRow
import io.github.q1029436821.dexcar.ui.components.SectionLabel
import io.github.q1029436821.dexcar.ui.theme.AmberWarning
import io.github.q1029436821.dexcar.ui.theme.ElectricCyan
import io.github.q1029436821.dexcar.ui.theme.MintGreen
import io.github.q1029436821.dexcar.ui.theme.StrokeGlass
import io.github.q1029436821.dexcar.ui.theme.TextPrimary
import io.github.q1029436821.dexcar.ui.theme.TextSecondary
import io.github.q1029436821.dexcar.update.UpdateCenter
import io.github.q1029436821.dexcar.update.UpdateInstaller
import io.github.q1029436821.dexcar.update.UpdateUiState
import kotlinx.coroutines.launch

/**
 * 设置页只保留日常会用到的三组：车机、画面、外观。
 * 权限、Shizuku、诊断、配对重置等系统级功能不再暴露在常规界面。
 */
@Composable
fun SettingsScreen(
    startup: StartupReadiness,
    snapshot: SessionSnapshot,
    onRefreshSetup: () -> Unit,
    modifier: Modifier = Modifier,
    linkConnected: Boolean = false,
) {
    var showPicker by rememberSaveable { mutableStateOf(false) }
    var showLogs by rememberSaveable { mutableStateOf(false) }

    if (showLogs) {
        DiagnosticsScreen(
            logs = snapshot.recentLogs,
            recording = snapshot.logRecording,
            lastExportPath = snapshot.lastExportPath,
            onToggleRecording = { DexCarRepo.setLogRecording(it) },
            onClearLogs = { DexCarRepo.clearLogs() },
            onExport = { DexCarRepo.exportLogs() },
            modifier = modifier,
            onBack = { showLogs = false },
            showProbes = false,
        )
        return
    }

    if (showPicker) {
        HeadUnitPickerScreen(
            connected = linkConnected,
            modifier = modifier,
            onOpenElectricVehicle = { showPicker = false },
            onClose = { showPicker = false },
        )
        return
    }

    Column(
        modifier = modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 12.dp, bottom = 14.dp),
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(
                "设置",
                color = TextPrimary,
                style = MaterialTheme.typography.headlineMedium.copy(fontWeight = androidx.compose.ui.text.font.FontWeight.Bold),
                modifier = Modifier.weight(1f),
            )
            Text(
                "SETTINGS",
                color = ElectricCyan,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    letterSpacing = 1.6.sp,
                ),
            )
        }
        Column(
            modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            CarSection(startup, linkConnected) { showPicker = true }
            DisplaySection(linkConnected)
            CallSection(linkConnected)
            AppearanceSection()
            UpdateSection()
            LogSection { showLogs = true }
            Text(
                "DexCar ${BuildConfig.VERSION_NAME}",
                color = TextSecondary,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            )
            Spacer(Modifier.height(12.dp))
        }
    }

}

@Composable
private fun CarSection(startup: StartupReadiness, connected: Boolean, onOpenPicker: () -> Unit) {
    val context = LocalContext.current
    val revision = SettingsRevision.value
    val selection = remember(revision) { HeadUnitProfiles.selection() }
    var autoConnect by remember(revision) { mutableStateOf(SettingsStore.autoConnect) }
    SectionLabel("车机")
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(enabled = !connected, onClick = onOpenPicker)
                .padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            CarBrandBadge(selection.profile?.id ?: selection.lockedProfile?.id.orEmpty(), selection.label, size = 44.dp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(selection.label, color = TextPrimary,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text("更换", color = if (connected) TextSecondary else ElectricCyan,
                style = MaterialTheme.typography.labelMedium)
        }
        HorizontalDivider(color = StrokeGlass.copy(alpha = 0.55f))
        SwitchLine(
            title = "上车自动连接",
            checked = autoConnect,
            enabled = startup.automaticReady || autoConnect,
            onCheckedChange = {
                DexCarRepo.setAutoConnect(context, it)
                autoConnect = SettingsStore.autoConnect
                SettingsRevision.bump()
            },
        )
    }
}


@Composable
private fun DisplaySection(connected: Boolean) {
    val revision = SettingsRevision.value
    var source by remember(revision) { mutableStateOf(SettingsStore.carSource) }
    val autoHint = SettingsStore.lastReceiverViewport?.let { "${it.first}×${it.second}" }
        ?: "${SettingsStore.videoWidth}×${SettingsStore.videoHeight}"

    SectionLabel("画面")
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)) {
        Text("画面来源", color = TextPrimary, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))
        AdaptiveChoiceGroup(
            options = listOf("system_carlife" to "CarLife+", "dex" to "DeX"),
            selected = if (source == "dex") "dex" else "system_carlife",
            onSelect = {
                if (!connected) {
                    source = it
                    SettingsStore.carSource = it
                    SettingsRevision.bump()
                }
            },
            enabled = { !connected },
        )
        if (connected) {
            Text("连接中不可切换画面来源", color = TextSecondary,
                style = MaterialTheme.typography.labelSmall,
                modifier = Modifier.padding(top = 6.dp))
        }

        SectionDivider()
        Text("分辨率", color = TextPrimary, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(6.dp))
        Text(
            "自动：跟随车机声明的画布与 DPI（当前 $autoHint）",
            color = TextSecondary,
            style = MaterialTheme.typography.labelSmall,
        )

        SectionDivider()
        Text("DeX 稳定性帧率", color = TextPrimary, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(6.dp))
        var fpsCap by remember(revision) { mutableStateOf(SettingsStore.dexFpsCap) }
        AdaptiveChoiceGroup(
            options = listOf(30 to "30FPS 稳态（推荐）", 60 to "60FPS 高刷"),
            selected = fpsCap,
            onSelect = {
                fpsCap = it
                SettingsStore.dexFpsCap = it
                SettingsRevision.bump()
            },
            enabled = { !connected },
        )
        Text(
            if (connected) "连接中不可切换，下次连接生效。默认 30FPS 恒定输出可明显降低编码发热，并让同码率下画面更清晰；仍受车机声明上限约束。"
            else "默认 30FPS 恒定输出可明显降低编码发热，并让同码率下画面更清晰；需要滑动更跟手时可切 60FPS。仍受车机声明上限约束。",
            color = TextSecondary,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(top = 6.dp),
        )
        SectionDivider()
        var lowPower by remember(revision) { mutableStateOf(SettingsStore.lowPowerVideo) }
        SwitchLine(
            title = "低功耗 20FPS",
            checked = lowPower,
            onCheckedChange = {
                lowPower = it
                SettingsStore.lowPowerVideo = it
                SettingsRevision.bump()
            },
        )
        Text(
            "整段会话维持 20FPS 上限；保持恒定帧率，减少静止/触摸切换时的编码器重配",
            color = TextSecondary,
            style = MaterialTheme.typography.labelSmall,
        )
        SectionDivider()
        var lockScreenOff by remember(revision) { mutableStateOf(SettingsStore.lockScreenOff) }
        SwitchLine(
            title = "锁屏真息屏",
            checked = lockScreenOff,
            onCheckedChange = {
                lockScreenOff = it
                SettingsStore.lockScreenOff = it
                SettingsRevision.bump()
            },
        )
        Text(
            "实验性，默认关闭：开启后锁屏会释放 FULL_WAKE_LOCK 且不自动唤醒屏幕，让手机屏幕完全熄灭；本机 One UI 真正 Doze 后可能把投屏限流到 1fps 甚至断流，若车机画面卡顿请关闭恢复锁屏保活。",
            color = TextSecondary,
            style = MaterialTheme.typography.labelSmall,
        )

        SectionDivider()
        var dexFontScale by remember(revision) { mutableStateOf(SettingsStore.dexFontScale) }
        Text("车机字体放大（仅车机屏）", color = TextPrimary, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))
        AdaptiveChoiceGroup(
            options = listOf(
                0f to "跟随手机",
                1.15f to "大 1.15",
                1.3f to "特大 1.30",
                1.45f to "超大 1.45",
            ),
            selected = if (dexFontScale >= 1f) dexFontScale else 0f,
            onSelect = {
                dexFontScale = it
                SettingsStore.dexFontScale = it
                SettingsRevision.bump()
            },
            enabled = { !connected },
        )
        Text(
            if (connected) "连接中不可切换，断开后修改，下次连接生效。"
            else "只放大车机虚拟屏的显示密度（把副屏 density 按倍率抬高，720p 上限 208dpi），三星桌面小组件、应用文字图标一起变大；不会改手机主屏字体。断开重连自动恢复。",
            color = TextSecondary,
            style = MaterialTheme.typography.labelSmall,
        )

        SectionDivider()
        var autoMapApp by remember(revision) { mutableStateOf(SettingsStore.dexAutoMapApp) }
        Text("连接后自动打开地图", color = TextPrimary, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))
        AdaptiveChoiceGroup(
            options = listOf("off" to "关闭", "amap" to "高德地图", "baidu" to "百度地图"),
            selected = if (autoMapApp == "amap" || autoMapApp == "baidu") autoMapApp else "off",
            onSelect = {
                autoMapApp = it
                SettingsStore.dexAutoMapApp = it
                SettingsRevision.bump()
            },
        )
        Text(
            "默认关闭。开启后连接 DeX 时自动以全屏打开所选地图；可正常全屏使用、返回或关闭，关闭地图回到桌面后不会再次自动拉起。若未安装所选地图会自动跳过。",
            color = TextSecondary,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun CallSection(connected: Boolean) {
    val revision = SettingsRevision.value
    var enabled by remember(revision) { mutableStateOf(SettingsStore.selfCallAudio) }
    SectionLabel("通话")
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp)) {
        SwitchLine(
            title = "车机通话（蜂窝 + 微信）",
            checked = enabled,
            enabled = !connected,
            onCheckedChange = {
                enabled = it
                SettingsStore.selfCallAudio = it
                SettingsRevision.bump()
            },
        )
        Text(
            "使用 CarPlay 通话界面与车机麦克风/扬声器接听电话，并把微信语音/视频通话声音改道到车机。" +
                "需要 Shizuku 已授权；改动在下次连接生效。若车机蓝牙 HFP 仍在线，系统可能优先走蓝牙电话。",
            color = TextSecondary,
            style = MaterialTheme.typography.labelSmall,
        )
    }
}

@Composable
private fun AppearanceSection() {
    val revision = SettingsRevision.value
    var mode by remember(revision) { mutableStateOf(SettingsStore.appThemeMode) }
    SectionLabel("外观")
    GlassPanel(contentPadding = PaddingValues(16.dp)) {
        AdaptiveChoiceGroup(
            options = AppThemeMode.entries.map { it to it.label },
            selected = mode,
            onSelect = {
                mode = it
                SettingsStore.appThemeMode = it
                SettingsRevision.bump()
            },
        )
    }
}

@Composable
private fun UpdateSection() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val state by UpdateCenter.state.collectAsStateWithLifecycle()
    val checking = state is UpdateUiState.Checking
    SectionLabel("关于与更新")
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(enabled = !checking) { scope.launch { UpdateCenter.check(context) } }
                .padding(vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    if (checking) "正在检查更新…" else "检查更新",
                    color = TextPrimary,
                    style = MaterialTheme.typography.titleSmall,
                )
                Text(
                    updateSummary(state),
                    color = if (state is UpdateUiState.Failed) AmberWarning else TextSecondary,
                    style = MaterialTheme.typography.labelSmall,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text("›", color = ElectricCyan, style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(start = 8.dp))
        }
        if (state is UpdateUiState.Available) {
            val info = (state as UpdateUiState.Available).info
            val titles = remember(info) { info.updateTitles() }
            SectionDivider()
            Column(
                modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    "发现新版本 ${info.version}（当前 ${UpdateCenter.currentVersion}）",
                    color = MintGreen,
                    style = MaterialTheme.typography.titleSmall,
                )
                if (titles.isNotEmpty()) {
                    Text(
                        titles.take(3).joinToString("\n") { "· $it" },
                        color = TextSecondary,
                        style = MaterialTheme.typography.labelSmall,
                        maxLines = 4,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    CapsuleButton(
                        text = if (info.apkUrl != null) "下载并安装" else "去 GitHub 下载",
                        onClick = {
                            if (info.apkUrl != null) UpdateInstaller.download(context, info)
                            else openGitHub(context, info.pageUrl)
                        },
                        modifier = Modifier.weight(1f),
                        filled = true,
                    )
                    CapsuleButton(
                        text = "GitHub 发布页",
                        onClick = { openGitHub(context, info.pageUrl) },
                        modifier = Modifier.weight(1f),
                        filled = false,
                    )
                }
            }
        }
        SectionDivider()
        InfoRow(label = "当前版本", value = "DexCar ${UpdateCenter.currentVersion}")
        InfoRow(
            label = "GitHub Releases",
            value = "查看更新日志 ›",
            onClick = { openGitHub(context, UpdateCenter.RELEASES_URL) },
        )
        InfoRow(
            label = "GitHub 仓库",
            value = "q1029436821/DexCar ›",
            onClick = { openGitHub(context, UpdateCenter.REPO_URL) },
        )
    }
}

private fun updateSummary(state: UpdateUiState): String = when (state) {
    UpdateUiState.Idle -> "启动时自动检查 GitHub 新版本，也可点此手动检查"
    UpdateUiState.Checking -> "正在查询 GitHub Releases…"
    is UpdateUiState.UpToDate -> "已是最新版本（${state.latest}）"
    is UpdateUiState.Available -> "发现新版本 ${state.info.version}，可直接在应用内下载安装"
    is UpdateUiState.Failed -> "检查失败：${state.message}"
}

private fun openGitHub(context: android.content.Context, url: String) {
    val opened = runCatching {
        context.startActivity(
            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                .addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
    }.isSuccess
    if (!opened) Toast.makeText(context, R.string.phone_update_no_browser, Toast.LENGTH_SHORT).show()
}

@Composable
private fun LogSection(onOpen: () -> Unit) {
    SectionLabel("诊断")
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .clickable(onClick = onOpen)
                .padding(vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text("运行日志", color = TextPrimary, style = MaterialTheme.typography.titleSmall)
                Text("查看、复制、导出这次连接日志", color = TextSecondary,
                    style = MaterialTheme.typography.labelSmall)
            }
            Text("›", color = ElectricCyan, style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(start = 8.dp))
        }
    }
}

@Composable
private fun SwitchLine(
    title: String,
    checked: Boolean,
    enabled: Boolean = true,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, color = TextPrimary, style = MaterialTheme.typography.titleSmall,
            modifier = Modifier.weight(1f))
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            enabled = enabled,
            colors = SwitchDefaults.colors(
                checkedThumbColor = io.github.q1029436821.dexcar.ui.theme.LocalAppPalette.current.onAccent,
                checkedTrackColor = ElectricCyan,
                uncheckedThumbColor = TextSecondary,
                uncheckedTrackColor = io.github.q1029436821.dexcar.ui.theme.LocalAppPalette.current.inset,
                uncheckedBorderColor = StrokeGlass,
            ),
        )
    }
}

@Composable
private fun SectionDivider() {
    HorizontalDivider(
        color = StrokeGlass.copy(alpha = 0.55f),
        modifier = Modifier.padding(vertical = 12.dp),
    )
}


internal class ShizukuSwitchState(saved: Boolean, connected: Boolean, shizukuReady: Boolean) {
    // Keep the user's opt-in across a temporary service stop without showing it as active.
    val checked = saved && shizukuReady
    val enabled = !connected && shizukuReady

    fun canChange(readyNow: Boolean, connectedNow: Boolean = false, sameSource: Boolean = true) =
        enabled && readyNow && !connectedNow && sameSource
}

internal fun instrumentMapHint(system: Boolean, connected: Boolean, permission: io.github.q1029436821.dexcar.shizuku.ShizukuState): Int = when (permission) {
    io.github.q1029436821.dexcar.shizuku.ShizukuState.NotInstalled -> io.github.q1029436821.dexcar.R.string.phone_instrument_map_install_shizuku
    io.github.q1029436821.dexcar.shizuku.ShizukuState.NotRunning -> io.github.q1029436821.dexcar.R.string.phone_instrument_map_start_shizuku
    io.github.q1029436821.dexcar.shizuku.ShizukuState.NotGranted -> io.github.q1029436821.dexcar.R.string.phone_instrument_map_authorize_shizuku
    io.github.q1029436821.dexcar.shizuku.ShizukuState.Ready -> when {
        connected -> io.github.q1029436821.dexcar.R.string.phone_instrument_map_disconnect
        system -> io.github.q1029436821.dexcar.R.string.phone_system_instrument_map_hint
        else -> io.github.q1029436821.dexcar.R.string.phone_instrument_map_hint
    }
}
