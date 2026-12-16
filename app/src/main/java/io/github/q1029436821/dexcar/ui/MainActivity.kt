@file:Suppress("DEPRECATION")   // 平台 API / 旧图标名已废弃但当前无替代，统一在此抑制
package io.github.q1029436821.dexcar.ui

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Home
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.withResumed
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import io.github.q1029436821.dexcar.ui.theme.StrokeGlass
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.q1029436821.dexcar.bluetooth.DISCOVERABLE_WINDOW_SECONDS
import io.github.q1029436821.dexcar.bluetooth.ReconnectDiscoverability
import io.github.q1029436821.dexcar.bluetooth.SystemDiscoverabilityPrompt
import io.github.q1029436821.dexcar.bluetooth.SystemDiscoverabilityRequest
import io.github.q1029436821.dexcar.core.LinkState
import io.github.q1029436821.dexcar.core.SessionSnapshot
import io.github.q1029436821.dexcar.perm.AppPermissions
import io.github.q1029436821.dexcar.session.DexCarRepo
import io.github.q1029436821.dexcar.session.StartupRequirements
import io.github.q1029436821.dexcar.settings.SettingsRevision
import io.github.q1029436821.dexcar.settings.SettingsStore
import io.github.q1029436821.dexcar.settings.ProjectionTarget
import io.github.q1029436821.dexcar.yadea.YadeaProjectionService
import java.lang.ref.WeakReference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import io.github.q1029436821.dexcar.ui.screens.HomeScreen
import io.github.q1029436821.dexcar.ui.screens.SettingsScreen
import io.github.q1029436821.dexcar.ui.theme.AmberWarning
import io.github.q1029436821.dexcar.ui.theme.CoralError
import io.github.q1029436821.dexcar.ui.theme.DeepSpace
import io.github.q1029436821.dexcar.ui.theme.ElectricCyan
import io.github.q1029436821.dexcar.ui.theme.DexCarBackground
import io.github.q1029436821.dexcar.ui.theme.DexCarTheme
import io.github.q1029436821.dexcar.ui.theme.MintGreen
import io.github.q1029436821.dexcar.ui.theme.SurfaceInset
import io.github.q1029436821.dexcar.ui.theme.SurfaceNavBar
import io.github.q1029436821.dexcar.update.UpdateCenter
import io.github.q1029436821.dexcar.update.UpdateUiState
import io.github.q1029436821.dexcar.ui.theme.TextPrimary
import kotlinx.coroutines.delay
import io.github.q1029436821.dexcar.ui.theme.TextSecondary

/** 单 Activity：底部两个 Tab（连接 / 设置），尽量把系统操作藏在后台。 */
class MainActivity : ComponentActivity() {
    internal companion object {
        const val ACTION_SHOW_PROJECTION = "io.github.q1029436821.dexcar.SHOW_PROJECTION"
        const val EXTRA_EXPORT_LOGS = "io.github.q1029436821.dexcar.extra.EXPORT_LOGS"
    }

    private val projectionHomeRequest = mutableIntStateOf(0)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_SHOW_PROJECTION) projectionHomeRequest.intValue++
    }

    private enum class DiscoverabilityPhase { PERMISSION, READY, DIALOG }
    private class DiscoverabilityRequest(val stillWaiting: () -> Boolean, val state: SystemDiscoverabilityRequest) {
        var phase = DiscoverabilityPhase.PERMISSION
    }

    private var pendingDiscoverability: DiscoverabilityRequest? = null
    private val discoverabilityLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        pendingDiscoverability?.takeIf { it.phase == DiscoverabilityPhase.DIALOG }
            ?.let { finishDiscoverability(it, result.resultCode.coerceAtLeast(0)) }
    }
    private val advertisePermissionLauncher = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val request = pendingDiscoverability?.takeIf { it.phase == DiscoverabilityPhase.PERMISSION }
            ?: return@registerForActivityResult
        if (!granted) finishDiscoverability(request, 0)
        else {
            request.phase = DiscoverabilityPhase.READY
            launchDiscoverabilityWhenResumed(request)
        }
    }

    private fun launchDiscoverabilityWhenResumed(request: DiscoverabilityRequest) {
        lifecycleScope.launch {
            lifecycle.withResumed {
                if (pendingDiscoverability === request && request.phase == DiscoverabilityPhase.READY) {
                    launchDiscoverability(request)
                }
            }
        }
    }

    private fun finishDiscoverability(request: DiscoverabilityRequest, seconds: Int?) {
        if (pendingDiscoverability !== request) return
        pendingDiscoverability = null
        request.state.finish(seconds)
    }

    private fun launchDiscoverability(request: DiscoverabilityRequest) {
        if (!request.stillWaiting() || isFinishing) {
            finishDiscoverability(request, null)
            return
        }
        request.phase = DiscoverabilityPhase.DIALOG
        runCatching {
            discoverabilityLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_DISCOVERABLE)
                .putExtra(BluetoothAdapter.EXTRA_DISCOVERABLE_DURATION, DISCOVERABLE_WINDOW_SECONDS))
            request.state.notePromptLaunched()
        }.onFailure {
            DexCarRepo.log("BT-DISCOVERY: 系统可发现确认无法启动：${it.javaClass.simpleName}")
            finishDiscoverability(request, null)
        }
    }

    private suspend fun requestDiscoverability(stillWaiting: () -> Boolean, state: SystemDiscoverabilityRequest) =
        withContext(Dispatchers.Main.immediate) {
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED) || isFinishing ||
                pendingDiscoverability != null || !stillWaiting() || !state.takeOwnership()) return@withContext
            val request = DiscoverabilityRequest(stillWaiting, state)
            pendingDiscoverability = request
            if (checkSelfPermission(Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED) {
                launchDiscoverability(request)
            } else {
                runCatching {
                    advertisePermissionLauncher.launch(Manifest.permission.BLUETOOTH_ADVERTISE)
                    request.state.notePromptLaunched()
                }
                    .onFailure { finishDiscoverability(request, null) }
            }
        }

    @Suppress("DEPRECATION")
    override fun onRetainCustomNonConfigurationInstance(): Any? = pendingDiscoverability

    override fun onDestroy() {
        if (!isChangingConfigurations) pendingDiscoverability?.let { finishDiscoverability(it, null) }
        pendingDiscoverability = null
        super.onDestroy()
    }

    @Suppress("DEPRECATION")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action == ACTION_SHOW_PROJECTION && savedInstanceState == null) projectionHomeRequest.intValue++
        // 供 adb / 自动化拉取本轮日志；正常启动不会触发。
        if (savedInstanceState == null && intent.getBooleanExtra(EXTRA_EXPORT_LOGS, false)) {
            DexCarRepo.exportLogs()
        }
        // ActivityResultRegistry restores the in-flight result with these same launchers.
        pendingDiscoverability = lastCustomNonConfigurationInstance as? DiscoverabilityRequest
        pendingDiscoverability?.takeIf { it.phase == DiscoverabilityPhase.READY }?.let(::launchDiscoverabilityWhenResumed)
        // 沉浸式：edge-to-edge + 透明状态栏，深空背景直铺到系统栏后面
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = android.graphics.Color.TRANSPARENT
        window.navigationBarColor = android.graphics.Color.TRANSPARENT
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }

        val host = WeakReference(this)
        val systemPrompt: SystemDiscoverabilityPrompt = { stillWaiting, request ->
            host.get()?.requestDiscoverability(stillWaiting, request)
        }
        setContent {
            val themeMode = remember(SettingsRevision.value) { SettingsStore.appThemeMode }
            DexCarTheme(mode = themeMode) {
                val dark = io.github.q1029436821.dexcar.ui.theme.LocalAppPalette.current.dark
                SideEffect {
                    window.statusBarColor = android.graphics.Color.TRANSPARENT
                    window.navigationBarColor = android.graphics.Color.TRANSPARENT
                    WindowInsetsControllerCompat(window, window.decorView).apply {
                        isAppearanceLightStatusBars = !dark
                        isAppearanceLightNavigationBars = !dark
                    }
                }
                MainContent(
                    projectionHomeRequest = projectionHomeRequest.intValue,
                    onStart = { DexCarRepo.connect(applicationContext, systemPrompt) },
                    systemPrompt = systemPrompt,
                )
            }
        }
    }
}

private enum class AppTab(val title: String, val icon: ImageVector) {
    Home("连接", Icons.Rounded.Home),
    Settings("设置", Icons.Rounded.Settings),
}

@Composable
private fun MainContent(projectionHomeRequest: Int, onStart: () -> Unit, systemPrompt: SystemDiscoverabilityPrompt) {
    val snapshot by DexCarRepo.snapshots.collectAsStateWithLifecycle()
    val discoveryOffer by ReconnectDiscoverability.bmwInvitationOffer.collectAsStateWithLifecycle()
    val yadea by YadeaProjectionService.sessionState.collectAsStateWithLifecycle()
    val target = remember(SettingsRevision.value) { SettingsStore.projectionTarget }
    val showingYadea = target == ProjectionTarget.Yadea || yadea.active
    val currentLink = if (showingYadea) yadea.link else snapshot.link
    val projectionBusy = currentLink is LinkState.Connected || currentLink is LinkState.Negotiating ||
        currentLink is LinkState.Stopping
    val visibleConnectionAttempt = snapshot.connectionAttemptId
    val context = LocalContext.current
    var tabIndex by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(projectionHomeRequest) {
        if (projectionHomeRequest > 0) tabIndex = AppTab.Home.ordinal
    }
    val tabs = AppTab.entries
    val current = tabs[tabIndex.coerceIn(tabs.indices)]

    // 权限快照：permVersion 变更即重算（申请结果回来后、或从系统设置返回时）
    var permVersion by remember { mutableIntStateOf(0) }
    var resumedOnce by remember { mutableStateOf(false) }

    // 从系统设置页返回（用户手动开权限/自启动/电池）后刷新清单
    val lifecycleOwner = LocalLifecycleOwner.current
    var startup by remember { mutableStateOf(StartupRequirements.read(context)) }
    LaunchedEffect(lifecycleOwner, permVersion, SettingsRevision.value) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                startup = withContext(Dispatchers.IO) { StartupRequirements.read(context) }
                delay(1_000)
            }
        }
    }
    LaunchedEffect(startup) {
        DexCarRepo.refreshSystemState()
    }
    LaunchedEffect(startup.automaticReady) {
        if (SettingsStore.autoConnect) {
            DexCarRepo.startAutomaticListening(context)
        }
    }
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                permVersion++
                resumedOnce = true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        permVersion++
        // 降级模式的连接预检也依赖这些权限，结果回来后刷新 Repo 快照
        DexCarRepo.onDegradedPermissionResult()
    }

    // 首启自动申请一次权限：HyperOS 对侧载应用默认拒绝通知等，
    // 不主动申请用户根本不知道要授权。必须等 Activity 真正 RESUMED 再弹，
    // 否则系统会直接丢弃请求。
    LaunchedEffect(resumedOnce) {
        if (!resumedOnce || AppPermissions.wasPrompted(context)) return@LaunchedEffect
        AppPermissions.markPrompted(context)
        val all = AppPermissions.missingForPermissionSetup(context,
            !showingYadea && SettingsStore.carSourceSelected && SettingsStore.carSource == "car_ui")
        if (all.isEmpty()) return@LaunchedEffect
        delay(300)
        permissionLauncher.launch(all)
    }

    // ---- 自动更新：启动时按 6 小时节流检查一次；有新版弹一次（可"稍后"）----
    val updateState by UpdateCenter.state.collectAsStateWithLifecycle()
    var updateDialogClosed by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (UpdateCenter.shouldAutoCheck(context)) UpdateCenter.check(context)
    }
    val newRelease = (updateState as? UpdateUiState.Available)?.info
    if (newRelease != null && !updateDialogClosed &&
        !UpdateCenter.isDismissed(context, newRelease.tag)
    ) {
        AlertDialog(
            onDismissRequest = { updateDialogClosed = true },
            containerColor = SurfaceInset,
            title = {
                Text(
                    text = "发现新版本 ${newRelease.version}",
                    color = TextPrimary,
                )
            },
            text = {
                Text(
                    text = buildString {
                        append("当前版本 ${UpdateCenter.currentVersion}。")
                        if (newRelease.notes.isNotBlank()) {
                            append("\n\n")
                            append(newRelease.notes.take(600))
                        }
                    },
                    color = TextSecondary,
                    style = MaterialTheme.typography.bodySmall,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    updateDialogClosed = true
                    val url = newRelease.apkUrl ?: newRelease.pageUrl
                    runCatching {
                        context.startActivity(
                            Intent(Intent.ACTION_VIEW, Uri.parse(url))
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                        )
                    }
                }) { Text("去下载", color = ElectricCyan) }
            },
            dismissButton = {
                TextButton(onClick = {
                    updateDialogClosed = true
                    UpdateCenter.dismiss(context, newRelease.tag)
                }) { Text("稍后", color = TextSecondary) }
            },
        )
    }

    Scaffold(
        containerColor = DeepSpace,
        topBar = { StatusStrip(link = currentLink) },
        bottomBar = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(SurfaceNavBar)
                    .windowInsetsPadding(WindowInsets.navigationBars),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(1.dp)
                        .background(StrokeGlass),
                )
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(66.dp),
                ) {
                    tabs.forEachIndexed { index, tab ->
                        val selected = tabIndex == index
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxSize()
                                .clickable { tabIndex = index }
                                .padding(vertical = 8.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.Center,
                        ) {
                            Box(
                                modifier = Modifier
                                    .width(28.dp)
                                    .height(3.dp)
                                    .clip(RoundedCornerShape(2.dp))
                                    .background(if (selected) ElectricCyan else Color.Transparent),
                            )
                            Spacer(Modifier.height(8.dp))
                            Icon(
                                imageVector = tab.icon,
                                contentDescription = tab.title,
                                tint = if (selected) ElectricCyan else TextSecondary,
                                modifier = Modifier.size(24.dp),
                            )
                            Spacer(Modifier.height(3.dp))
                            Text(
                                text = tab.title,
                                color = if (selected) ElectricCyan else TextSecondary,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    letterSpacing = 1.2.sp,
                                ),
                            )
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
        ) {
            DexCarBackground()
            Crossfade(
                targetState = current,
                animationSpec = tween(300),
                label = "tab-crossfade",
            ) { tab ->
                when (tab) {
                    AppTab.Home -> if (showingYadea) {
                        io.github.q1029436821.dexcar.ui.screens.YadeaHomeScreen(startup, yadea)
                    } else HomeScreen(
                        startup = startup,
                        snapshot = snapshot,
                        onStart = onStart,
                        onMakeDiscoverable = discoveryOffer?.takeIf { it.attempt == visibleConnectionAttempt }
                            ?.let { offer -> { offer.choose(systemPrompt) } },
                        onStop = { DexCarRepo.disconnect(visibleConnectionAttempt) },
                        onToggleAutoConnect = { DexCarRepo.setAutoConnect(context, it) },
                        onOpenSettings = { tabIndex = AppTab.Settings.ordinal },
                        onRequestPermissions = {
                            val all = AppPermissions.missingForPermissionSetup(context, startup.source == "car_ui")
                            if (all.isNotEmpty()) permissionLauncher.launch(all)
                        },
                    )

                    AppTab.Settings -> SettingsScreen(
                        startup = startup,
                        snapshot = snapshot,
                        onRefreshSetup = { permVersion++ },
                        linkConnected = projectionBusy,
                    )
                }
            }
        }
    }
}

/**
 * 顶部品牌条：琥珀色 DC 标记 + DexCar 字标 + 右侧连接态胶囊。
 */
@Composable
private fun StatusStrip(link: LinkState, modifier: Modifier = Modifier) {
    val p = io.github.q1029436821.dexcar.ui.theme.LocalAppPalette.current
    val dotColor = when (link) {
        is LinkState.Connected -> MintGreen
        is LinkState.Negotiating -> ElectricCyan
        is LinkState.Failed -> CoralError
        is LinkState.Stopping -> AmberWarning
        is LinkState.Idle -> TextSecondary
    }
    val statusText = (link as? LinkState.Connected)?.carName?.takeIf { it.isNotBlank() }?.take(8)
        ?: when (link) {
            is LinkState.Negotiating -> "连接中"
            is LinkState.Failed -> "连接失败"
            is LinkState.Stopping -> "断开中"
            else -> "未连接"
        }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(DeepSpace)
            .windowInsetsPadding(WindowInsets.statusBars)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(ElectricCyan),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "DC",
                color = p.onAccent,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Black,
                    letterSpacing = 0.5.sp,
                ),
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = "DEXCAR",
                style = MaterialTheme.typography.titleMedium.copy(
                    letterSpacing = 3.sp,
                    fontWeight = FontWeight.Black,
                    fontFamily = FontFamily.Monospace,
                ),
                color = TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                text = "SAMSUNG DEX · CARPLAY",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    letterSpacing = 1.2.sp,
                ),
                color = TextSecondary,
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(8.dp))
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(p.inset)
                .padding(horizontal = 12.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .background(dotColor, CircleShape),
            )
            Spacer(Modifier.width(7.dp))
            Text(
                text = statusText,
                style = MaterialTheme.typography.labelMedium.copy(
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.6.sp,
                ),
                color = if (link is LinkState.Failed) CoralError else TextPrimary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .height(1.dp)
            .background(StrokeGlass),
    )
}
