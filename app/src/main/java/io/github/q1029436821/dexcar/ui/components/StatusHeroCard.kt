package io.github.q1029436821.dexcar.ui.components

import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PowerSettingsNew
import androidx.compose.material.icons.rounded.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.q1029436821.dexcar.core.LinkState
import io.github.q1029436821.dexcar.ui.theme.AmberWarning
import io.github.q1029436821.dexcar.ui.theme.CoralError
import io.github.q1029436821.dexcar.ui.theme.ElectricCyan
import io.github.q1029436821.dexcar.ui.theme.LocalAppPalette
import io.github.q1029436821.dexcar.ui.theme.MintGreen
import io.github.q1029436821.dexcar.ui.theme.TextPrimary
import io.github.q1029436821.dexcar.ui.theme.TextSecondary
import java.util.Locale
import kotlinx.coroutines.delay

/**
 * 首页主状态卡（新扁平车机 HUD 风格）：
 * 左侧大号状态环 + 右侧状态标题/副标题/计时，底部 56dp 大按钮。
 * 只用黑、白、灰与琥珀强调色；异常仅用红色文字提示。
 */
@Composable
fun StatusHeroCard(
    link: LinkState,
    videoStarted: Boolean = true,
    connectionAttemptId: Long = 0L,
    autoConnectEnabled: Boolean = true,
    startEnabled: Boolean = true,
    startBlockReason: String? = null,
    onStartClick: () -> Unit,
    onStopClick: () -> Unit,
    onMakeDiscoverable: (() -> Unit)? = null,
    onToggleAutoConnect: ((Boolean) -> Unit)? = null,
    autoConnectToggleEnabled: Boolean = true,
    profileLabel: String? = null,
    profileId: String = "",
    badgeKey: String = "",
    modifier: Modifier = Modifier,
    idleHint: String? = null,
    connectedLabel: String = "控制已连接",
    manualRetryHint: String = "请检查蓝牙与车机状态后重试",
) {
    val p = LocalAppPalette.current
    var nowMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(link) {
        if (link is LinkState.Connected) {
            while (true) {
                nowMillis = System.currentTimeMillis()
                delay(1000L)
            }
        }
    }

    val videoPending = link is LinkState.Connected && !videoStarted
    val accent = when (link) {
        is LinkState.Connected -> if (videoPending) ElectricCyan else MintGreen
        is LinkState.Failed -> CoralError
        is LinkState.Negotiating -> ElectricCyan
        is LinkState.Stopping -> AmberWarning
        is LinkState.Idle -> ElectricCyan
    }
    val stateIndex = when (link) {
        is LinkState.Idle -> 0
        is LinkState.Negotiating -> 1
        is LinkState.Connected -> 2
        is LinkState.Stopping -> 3
        is LinkState.Failed -> 4
    }
    val stateTag = when (link) {
        is LinkState.Idle -> "STANDBY"
        is LinkState.Negotiating -> "LINKING"
        is LinkState.Connected -> if (videoPending) "WAITING" else "ONLINE"
        is LinkState.Stopping -> "STOPPING"
        is LinkState.Failed -> "ERROR"
    }
    val headline = when (link) {
        is LinkState.Idle -> "等待启动"
        is LinkState.Negotiating -> "正在连接"
        is LinkState.Connected -> if (videoPending) "正在建立画面" else link.carName.ifBlank { "车机已连接" }
        is LinkState.Stopping -> "正在断开"
        is LinkState.Failed -> "连接失败"
    }
    val detail = when (link) {
        is LinkState.Idle -> idleHint ?: "点击下方按钮开始投屏"
        is LinkState.Negotiating -> link.step
        is LinkState.Connected -> if (videoPending) {
            "控制已连接，等待首帧画面"
        } else {
            val elapsed = ((nowMillis - link.sinceMillis).coerceAtLeast(0L)) / 1000L
            val mm = elapsed / 60
            val ss = elapsed % 60
            "$connectedLabel · ${String.format(Locale.US, "%02d:%02d", mm, ss)}"
        }
        is LinkState.Stopping -> "正在收尾当前会话"
        is LinkState.Failed -> link.reason.ifBlank { manualRetryHint }
    }

    GlassPanel(
        modifier = modifier.fillMaxWidth(),
        glow = link !is LinkState.Idle,
        contentPadding = androidx.compose.foundation.layout.PaddingValues(18.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = (profileLabel ?: "DEXCAR").uppercase(Locale.ROOT),
                color = TextSecondary,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.6.sp,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = stateTag,
                color = accent,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.6.sp,
                ),
            )
        }

        Spacer(Modifier.height(14.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            StatusRing(state = link, accent = accent, waitingForVideo = videoPending, icon = when (link) {
                is LinkState.Connected -> if (videoPending) Icons.Rounded.Bluetooth else Icons.Rounded.Check
                is LinkState.Failed -> Icons.Rounded.Warning
                is LinkState.Negotiating, is LinkState.Stopping -> Icons.Rounded.Bluetooth
                is LinkState.Idle -> Icons.Rounded.PowerSettingsNew
            })
            Spacer(Modifier.width(18.dp))
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Crossfade(targetState = headline, label = "hero-headline") { text ->
                    Text(
                        text = text,
                        color = TextPrimary,
                        style = MaterialTheme.typography.headlineMedium.copy(
                            fontWeight = FontWeight.Bold,
                            fontSize = 26.sp,
                            lineHeight = 32.sp,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                Crossfade(targetState = detail, label = "hero-detail") { text ->
                    Text(
                        text = text,
                        color = if (link is LinkState.Failed) CoralError else TextSecondary,
                        style = MaterialTheme.typography.bodyMedium.copy(
                            fontFamily = if (link is LinkState.Connected) FontFamily.Monospace else FontFamily.Default,
                            fontSize = 13.sp,
                        ),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        Spacer(Modifier.height(18.dp))

        when (link) {
            is LinkState.Idle, is LinkState.Failed -> {
                CapsuleButton(
                    text = if (link is LinkState.Failed) "重试连接" else "启动连接",
                    onClick = onStartClick,
                    modifier = Modifier.fillMaxWidth(),
                    enabled = startEnabled,
                    filled = true,
                )
                if (!startEnabled && !startBlockReason.isNullOrBlank()) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        text = startBlockReason,
                        color = AmberWarning,
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.padding(horizontal = 2.dp),
                    )
                }
            }
            is LinkState.Negotiating, is LinkState.Stopping -> {
                CapsuleButton(
                    text = "停止",
                    onClick = onStopClick,
                    modifier = Modifier.fillMaxWidth(),
                    filled = false,
                    containerColor = CoralError,
                    borderColor = CoralError,
                )
            }
            is LinkState.Connected -> {
                CapsuleButton(
                    text = "断开连接",
                    onClick = onStopClick,
                    modifier = Modifier.fillMaxWidth(),
                    filled = false,
                    containerColor = CoralError,
                    borderColor = CoralError,
                )
            }
        }

        if (onMakeDiscoverable != null) {
            Spacer(Modifier.height(8.dp))
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(8.dp))
                    .clickable(onClick = onMakeDiscoverable)
                    .padding(vertical = 10.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Rounded.Bluetooth, contentDescription = null, tint = ElectricCyan, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("让车机发现本机", color = ElectricCyan, style = MaterialTheme.typography.labelLarge)
            }
        }

        if (onToggleAutoConnect != null) {
            Spacer(Modifier.height(6.dp))
            GlassPanel(contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp), cornerRadius = 10.dp) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("上车自动连接", color = TextPrimary, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "打开后进入车机范围自动重连",
                            color = TextSecondary,
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    Switch(
                        checked = autoConnectEnabled,
                        onCheckedChange = onToggleAutoConnect,
                        enabled = autoConnectToggleEnabled,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = p.onAccent,
                            checkedTrackColor = p.accent,
                            uncheckedThumbColor = TextSecondary,
                            uncheckedTrackColor = p.inset,
                            uncheckedBorderColor = p.outline,
                        ),
                    )
                }
            }
        }
    }
}

@Composable
private fun StatusRing(
    state: LinkState,
    accent: Color,
    icon: ImageVector,
    waitingForVideo: Boolean = false,
) {
    val p = LocalAppPalette.current
    val transition = rememberInfiniteTransition(label = "status-ring")
    val rotation by transition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing), RepeatMode.Restart),
        label = "ring-spin",
    )
    val pulse by transition.animateFloat(
        initialValue = 0.35f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(900), RepeatMode.Reverse),
        label = "ring-pulse",
    )
    val ringColor = accent
    val spinning = state is LinkState.Negotiating || state is LinkState.Stopping || waitingForVideo
    Box(
        modifier = Modifier.size(88.dp),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(88.dp).then(if (spinning) Modifier.rotate(rotation) else Modifier)) {
            val stroke = 6.dp.toPx()
            val inset = stroke / 2f
            val arcSize = Size(size.width - stroke, size.height - stroke)
            drawArc(
                color = ringColor.copy(alpha = 0.16f),
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = Offset(inset, inset),
                size = arcSize,
                style = Stroke(width = stroke),
            )
            if (spinning) {
                drawArc(
                    color = ringColor,
                    startAngle = -90f,
                    sweepAngle = 110f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            } else if (state is LinkState.Connected && !waitingForVideo) {
                drawArc(
                    color = ringColor,
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            } else {
                drawArc(
                    color = ringColor.copy(alpha = if (state is LinkState.Idle) pulse else 0.8f),
                    startAngle = -90f,
                    sweepAngle = 360f,
                    useCenter = false,
                    topLeft = Offset(inset, inset),
                    size = arcSize,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
            }
        }
        Box(
            modifier = Modifier
                .size(62.dp)
                .clip(RoundedCornerShape(31.dp))
                .background(p.inset),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = accent,
                modifier = Modifier.size(30.dp),
            )
        }
    }
}
