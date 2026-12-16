package io.github.q1029436821.dexcar.ui.screens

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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.q1029436821.dexcar.BuildConfig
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
import io.github.q1029436821.dexcar.ui.components.CarBrandBadge
import io.github.q1029436821.dexcar.ui.components.GlassPanel
import io.github.q1029436821.dexcar.ui.components.SectionLabel
import io.github.q1029436821.dexcar.ui.theme.AmberWarning
import io.github.q1029436821.dexcar.ui.theme.ElectricCyan
import io.github.q1029436821.dexcar.ui.theme.StrokeGlass
import io.github.q1029436821.dexcar.ui.theme.TextPrimary
import io.github.q1029436821.dexcar.ui.theme.TextSecondary

/**
 * 设置页只保留日常会用到的四组：车机、画面、应用、外观。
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
    var showProjectionApps by rememberSaveable { mutableStateOf(false) }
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
            if (SettingsStore.carSource != "dex") {
                AppSection { showProjectionApps = true }
            }
            AppearanceSection()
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

    if (showProjectionApps) {
        ProjectionAppsDialog { showProjectionApps = false }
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
    var autoResolution by remember(revision) { mutableStateOf(SettingsStore.dexAutoResolution) }
    val resolution = if (autoResolution) "auto"
        else when {
            SettingsStore.videoWidth >= 2560 -> "1440P"
            SettingsStore.videoWidth >= 1920 -> "1080P"
            else -> "720P"
        }
    var refresh by remember(revision) { mutableStateOf(SettingsStore.dexRefresh) }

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
        Spacer(Modifier.height(8.dp))
        AdaptiveChoiceGroup(
            options = listOf("auto" to "自动", "720P" to "720P", "1080P" to "1080P", "1440P" to "1440P"),
            selected = resolution,
            onSelect = { picked ->
                when (picked) {
                    "auto" -> {
                        autoResolution = true
                        SettingsStore.dexAutoResolution = true
                    }
                    "720P" -> { autoResolution = false; SettingsStore.dexAutoResolution = false; SettingsStore.videoWidth = 1280; SettingsStore.videoHeight = 720 }
                    "1080P" -> { autoResolution = false; SettingsStore.dexAutoResolution = false; SettingsStore.videoWidth = 1920; SettingsStore.videoHeight = 1080 }
                    "1440P" -> { autoResolution = false; SettingsStore.dexAutoResolution = false; SettingsStore.videoWidth = 2560; SettingsStore.videoHeight = 1440 }
                }
                SettingsRevision.bump()
            },
        )
        val autoHint = SettingsStore.lastReceiverViewport?.let { "${it.first}×${it.second}" }
        Text(
            if (autoResolution) "自动：优先跟随车机声明的画布" + (autoHint?.let { "（上次 $it）" } ?: "") else "当前固定 ${SettingsStore.videoWidth}×${SettingsStore.videoHeight}",
            color = TextSecondary,
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(top = 6.dp),
        )

        SectionDivider()
        Text("DeX 刷新率", color = TextPrimary, style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))
        AdaptiveChoiceGroup(
            options = listOf(120 to "自适应", 60 to "60Hz", 30 to "30Hz"),
            selected = refresh,
            onSelect = {
                refresh = it
                SettingsStore.dexRefresh = it
                SettingsRevision.bump()
            },
        )

    }
}

@Composable
private fun AppSection(onOpenApps: () -> Unit) {
    SectionLabel("应用")
    GlassPanel(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().clickable(onClick = onOpenApps)
                .padding(vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("自定义投屏应用", color = TextPrimary,
                style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
            Text("${CarUiSettings.projectionPackages.size} 个", color = TextSecondary,
                style = MaterialTheme.typography.bodySmall)
            Text("›", color = ElectricCyan, style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(start = 8.dp))
        }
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
