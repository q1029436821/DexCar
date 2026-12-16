package io.github.q1029436821.dexcar.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color

/**
 * DexCar 2026 minimal dark palette.
 * 黑底 + 单一琥珀强调色，只用文字亮度区分层级，不再使用青/紫/绿多强调色。
 */
@Immutable
data class AppPalette(
    val dark: Boolean,
    val background: Color,
    val panel: Color,
    val outline: Color,
    val accent: Color,
    val secondary: Color,
    val success: Color,
    val warning: Color,
    val error: Color,
    val text: Color,
    val secondaryText: Color,
    val onAccent: Color,
    val inset: Color,
    val navigation: Color,
    val scrim: Color,
)

val DarkAppPalette = AppPalette(
    dark = true,
    background = Color(0xFF060608),
    panel = Color(0xFF101114),
    outline = Color(0xFF24262B),
    accent = Color(0xFFFF9F1C),
    secondary = Color(0xFFFFB84D),
    success = Color(0xFFFF9F1C),
    warning = Color(0xFFFFC266),
    error = Color(0xFFFF5A5A),
    text = Color(0xFFF4F4F5),
    secondaryText = Color(0xFF8A8D96),
    onAccent = Color(0xFF0A0A0C),
    inset = Color(0xFF17181C),
    navigation = Color(0xFF0A0B0D),
    scrim = Color(0xB3000000),
)

val LightAppPalette = AppPalette(
    dark = false,
    background = Color(0xFFF4F4F1),
    panel = Color(0xFFFFFFFF),
    outline = Color(0xFFDEDED8),
    accent = Color(0xFFB45309),
    secondary = Color(0xFF92400E),
    success = Color(0xFFB45309),
    warning = Color(0xFF92400E),
    error = Color(0xFFB91C1C),
    text = Color(0xFF17181A),
    secondaryText = Color(0xFF66686E),
    onAccent = Color(0xFFFFFFFF),
    inset = Color(0xFFECECE8),
    navigation = Color(0xFFFFFFFF),
    scrim = Color(0x99000000),
)

val LocalAppPalette = staticCompositionLocalOf { DarkAppPalette }

// 保留旧 token 名称，全部映射到新配色，避免未重写的页面残留旧视觉。
val DeepSpace: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.background

val PanelGlass: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.panel

val StrokeGlass: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.outline

val ElectricCyan: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.accent

val NebulaViolet: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.secondary

val MintGreen: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.success

val AmberWarning: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.warning

val CoralError: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.error

val TextPrimary: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.text

val TextSecondary: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.secondaryText

val InkBlack: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.onAccent

val SurfaceInset: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.inset

val SurfaceNavBar: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.navigation

val ScrimDeepSpace: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.scrim

/** 强调色低透明度底，用于选中态/徽标。 */
val AccentWash: Color
    @Composable @ReadOnlyComposable get() = LocalAppPalette.current.accent.copy(alpha = 0.14f)
