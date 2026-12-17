package io.github.q1029436821.dexcar.ui.screens

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowForward
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.q1029436821.dexcar.core.SessionSnapshot
import io.github.q1029436821.dexcar.headunit.HeadUnitProfiles
import io.github.q1029436821.dexcar.perm.AppPermissions
import io.github.q1029436821.dexcar.session.StartupReadiness
import io.github.q1029436821.dexcar.settings.SettingsRevision
import io.github.q1029436821.dexcar.settings.SettingsStore
import io.github.q1029436821.dexcar.shizuku.ShizukuTools
import io.github.q1029436821.dexcar.ui.components.GlassPanel
import io.github.q1029436821.dexcar.ui.components.SectionLabel
import io.github.q1029436821.dexcar.ui.components.StatusHeroCard
import io.github.q1029436821.dexcar.ui.theme.AmberWarning
import io.github.q1029436821.dexcar.ui.theme.ElectricCyan
import io.github.q1029436821.dexcar.ui.theme.StrokeGlass
import io.github.q1029436821.dexcar.ui.theme.TextPrimary
import io.github.q1029436821.dexcar.ui.theme.TextSecondary

/**
 * 首页（车机 HUD 风格）：
 * 顶部待处理提示 → 主状态大卡 → 当前车机与画面两张大按钮配置卡。
 */
@Composable
fun HomeScreen(
    startup: StartupReadiness,
    snapshot: SessionSnapshot,
    onStart: () -> Unit,
    onMakeDiscoverable: (() -> Unit)?,
    onStop: () -> Unit,
    onToggleAutoConnect: (Boolean) -> Unit,
    onOpenSettings: () -> Unit,
    onRequestPermissions: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val revision = SettingsRevision.value
    val autoConnect = remember(revision) { SettingsStore.autoConnect }
    val selection = remember(revision) { HeadUnitProfiles.selection() }
    val profile = selection.profile ?: selection.lockedProfile
    val source = remember(revision) { SettingsStore.carSource }
    val sourceLabel = when (source) {
        "dex" -> "Samsung DeX"
        "system_carlife" -> "三星 CarLife+"
        "carwith" -> "CarWith"
        "car_ui" -> "自绘车机 UI"
        else -> "未选择"
    }
    val resolution = remember(revision) {
        val w = SettingsStore.videoWidth
        val h = SettingsStore.videoHeight
        "自动 · " + when {
            w >= 2560 -> "1440P"
            w >= 1920 && h >= 1200 -> "1200P"
            w >= 1920 -> "1080P"
            w == 1280 && h == 720 -> "720P"
            else -> "${w}×${h}"
        }
    }
    val refresh = "自适应"
    val startBlockReason = (listOfNotNull(selection.blockReason) + startup.manualIssues).joinToString("；")

    val issue = startup.manualIssues.firstOrNull()
        ?: if (!startup.overlayAllowed) "允许悬浮窗权限，才能自动唤醒" else null

    fun fixIssue() {
        when {
            startup.missingPermissions.isNotEmpty() -> onRequestPermissions()
            !startup.bluetoothEnabled || !startup.wifiEnabled ->
                context.startActivity(Intent(Settings.ACTION_WIRELESS_SETTINGS))
            !startup.locationEnabled ->
                context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
            startup.source == "dex" && !startup.shizukuReady -> {
                when (ShizukuTools.status.value) {
                    io.github.q1029436821.dexcar.shizuku.ShizukuState.NotGranted ->
                        ShizukuTools.requestPermissionIfNeeded()
                    else -> ShizukuTools.openShizukuApp(context)
                }
            }
            !startup.overlayAllowed -> AppPermissions.openOverlaySettings(context)
            else -> onRequestPermissions()
        }
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (issue != null) {
            GlassPanel(
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 12.dp),
                glow = true,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(34.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(AmberWarning.copy(alpha = 0.14f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.Warning, contentDescription = null, tint = AmberWarning, modifier = Modifier.size(19.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("还需处理", color = TextPrimary, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                        Text(issue, color = TextSecondary, style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    TextButton(onClick = ::fixIssue, contentPadding = PaddingValues(horizontal = 8.dp)) {
                        Text("处理", color = ElectricCyan, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }

        StatusHeroCard(
            startEnabled = startup.manualReady && selection.profile != null,
            startBlockReason = if (issue != null) "" else startBlockReason,
            link = snapshot.link,
            videoStarted = snapshot.pipeline.active && snapshot.pipeline.writtenFrames > 0,
            connectionAttemptId = snapshot.connectionAttemptId,
            autoConnectEnabled = autoConnect,
            onStartClick = onStart,
            onMakeDiscoverable = onMakeDiscoverable,
            onStopClick = onStop,
            onToggleAutoConnect = onToggleAutoConnect,
            autoConnectToggleEnabled = startup.automaticReady || autoConnect,
            profileLabel = selection.label,
            profileId = profile?.id.orEmpty(),
        )

        SectionLabel("当前配置")

        if (source == "dex") {
            // DeX 场景只保留一个当前配置入口，避免把车机档案与画面输出误看成两份配置。
            QuickCard(
                title = "当前配置",
                value = sourceLabel,
                meta = "$resolution · $refresh · ${selection.label}",
                onClick = onOpenSettings,
            )
        } else {
            QuickCard(
                title = "车机档案",
                value = selection.label,
                meta = profile?.id?.takeIf { it.isNotBlank() } ?: "未选择匹配档案",
                onClick = onOpenSettings,
            )
            QuickCard(
                title = "画面输出",
                value = sourceLabel,
                meta = "$resolution · $refresh",
                onClick = onOpenSettings,
            )
        }

        Spacer(Modifier.height(4.dp))
    }
}

@Composable
private fun QuickCard(
    title: String,
    value: String,
    meta: String,
    onClick: () -> Unit,
) {
    GlassPanel(contentPadding = PaddingValues(0.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .clickable(onClick = onClick)
                .padding(horizontal = 16.dp, vertical = 15.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                Text(
                    text = title.uppercase(),
                    color = TextSecondary,
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        letterSpacing = 1.2.sp,
                    ),
                )
                Text(
                    text = value,
                    color = TextPrimary,
                    style = MaterialTheme.typography.titleMedium.copy(fontWeight = FontWeight.Bold, fontSize = 18.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = meta,
                    color = TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.width(10.dp))
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(ElectricCyan.copy(alpha = 0.12f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Rounded.ArrowForward, contentDescription = "修改", tint = ElectricCyan, modifier = Modifier.size(18.dp))
            }
        }
    }
}


internal fun io.github.q1029436821.dexcar.session.StartupReadiness.radioSettingsEntries(): List<Pair<Int, String>> = buildList {
    if (!bluetoothEnabled) add(io.github.q1029436821.dexcar.R.string.phone_open_bluetooth_settings to android.provider.Settings.ACTION_BLUETOOTH_SETTINGS)
    if (!wifiEnabled) add(io.github.q1029436821.dexcar.R.string.phone_open_wifi_settings to android.provider.Settings.ACTION_WIFI_SETTINGS)
}
