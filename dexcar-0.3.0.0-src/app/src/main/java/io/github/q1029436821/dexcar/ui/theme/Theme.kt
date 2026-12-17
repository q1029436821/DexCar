package io.github.q1029436821.dexcar.ui.theme

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.q1029436821.dexcar.settings.AppThemeMode

/** 平面化后的“渐变”集合：全部退化为同一颜色的实色 Brush，保证旧调用点无需改动。 */
@Immutable
data class GradientSpecs(
    val accent: Brush,
    val heroIdle: Brush,
    val heroNegotiating: Brush,
    val heroConnected: Brush,
    val heroFailed: Brush,
    val screenBase: Brush,
)

/** 面板规格：无毛玻璃、无辉光，只有实色底 + 1px 描边 + 小圆角。 */
@Immutable
data class GlassSpecs(
    val panelBrush: Brush,
    /** 上游新组件（LiquidGlass 等）使用的纯色面板底色。 */
    val panelTint: Color,
    val strokeColor: Color,
    val strokeWidth: Dp = 1.dp,
    val cornerRadius: Dp = 14.dp,
    val glowColor: Color,
    val scrimColor: Color,
)

private fun solid(color: Color) = Brush.linearGradient(listOf(color, color))

private fun gradientsFor(p: AppPalette) = GradientSpecs(
    accent = solid(p.accent),
    heroIdle = solid(p.panel),
    heroNegotiating = solid(p.panel),
    heroConnected = solid(p.panel),
    heroFailed = solid(p.panel),
    screenBase = solid(p.background),
)

private fun glassFor(p: AppPalette) = GlassSpecs(
    panelBrush = solid(p.panel),
    panelTint = p.panel,
    strokeColor = p.outline,
    glowColor = p.accent,
    scrimColor = p.scrim,
    cornerRadius = 14.dp,
)

val LocalGradients = staticCompositionLocalOf { gradientsFor(DarkAppPalette) }
val LocalGlass = staticCompositionLocalOf { glassFor(DarkAppPalette) }

@Composable
private fun schemeFor(p: AppPalette, dark: Boolean) = if (dark) darkColorScheme(
    primary = p.accent,
    onPrimary = p.onAccent,
    primaryContainer = p.accent.copy(alpha = 0.16f),
    onPrimaryContainer = p.accent,
    secondary = p.accent,
    onSecondary = p.onAccent,
    secondaryContainer = p.accent.copy(alpha = 0.16f),
    onSecondaryContainer = p.accent,
    tertiary = p.accent,
    onTertiary = p.onAccent,
    tertiaryContainer = p.accent.copy(alpha = 0.12f),
    onTertiaryContainer = p.accent,
    error = p.error,
    onError = Color.White,
    errorContainer = p.error.copy(alpha = 0.12f),
    onErrorContainer = p.error,
    background = p.background,
    onBackground = p.text,
    surface = p.background,
    onSurface = p.text,
    surfaceVariant = p.inset,
    onSurfaceVariant = p.secondaryText,
    surfaceTint = p.accent,
    inverseSurface = p.text,
    inverseOnSurface = p.background,
    inversePrimary = p.onAccent,
    outline = p.outline,
    outlineVariant = p.outline,
    scrim = Color.Black,
    surfaceContainerLowest = Color(0xFF08090B),
    surfaceContainerLow = Color(0xFF0C0D10),
    surfaceContainer = p.panel,
    surfaceContainerHigh = p.inset,
    surfaceContainerHighest = Color(0xFF1D1F24),
) else lightColorScheme(
    primary = p.accent,
    onPrimary = p.onAccent,
    primaryContainer = p.accent.copy(alpha = 0.12f),
    onPrimaryContainer = p.accent,
    secondary = p.accent,
    onSecondary = p.onAccent,
    secondaryContainer = p.accent.copy(alpha = 0.12f),
    onSecondaryContainer = p.accent,
    tertiary = p.accent,
    onTertiary = p.onAccent,
    tertiaryContainer = p.accent.copy(alpha = 0.10f),
    onTertiaryContainer = p.accent,
    error = p.error,
    onError = Color.White,
    errorContainer = p.error.copy(alpha = 0.12f),
    onErrorContainer = p.error,
    background = p.background,
    onBackground = p.text,
    surface = p.background,
    onSurface = p.text,
    surfaceVariant = p.inset,
    onSurfaceVariant = p.secondaryText,
    surfaceTint = p.accent,
    inverseSurface = p.text,
    inverseOnSurface = p.background,
    inversePrimary = p.onAccent,
    outline = p.outline,
    outlineVariant = p.outline,
    scrim = Color.Black,
    surfaceContainerLowest = Color.White,
    surfaceContainerLow = Color(0xFFF9F9F7),
    surfaceContainer = p.panel,
    surfaceContainerHigh = p.inset,
    surfaceContainerHighest = Color(0xFFE4E4DE),
)

@Composable
fun DexCarTheme(
    mode: AppThemeMode = AppThemeMode.Dark,
    content: @Composable () -> Unit,
) {
    val dark = mode.isDark(isSystemInDarkTheme())
    val p = if (dark) DarkAppPalette else LightAppPalette
    val colorScheme = schemeFor(p, dark)
    CompositionLocalProvider(
        LocalAppPalette provides p,
        LocalGradients provides remember(p) { gradientsFor(p) },
        LocalGlass provides remember(p) { glassFor(p) },
    ) {
        MaterialTheme(colorScheme = colorScheme, content = content)
    }
}

/** 纯黑底 + 极淡的工程网格线，替代原来的青紫径向光晕。 */
@Composable
fun DexCarBackground(modifier: Modifier = Modifier) {
    val p = LocalAppPalette.current
    Canvas(modifier = modifier.fillMaxSize()) {
        drawRect(p.background)
        if (p.dark) {
            val step = 36.dp.toPx()
            val lineColor = Color.White.copy(alpha = 0.025f)
            var x = 0f
            while (x < size.width) {
                drawLine(lineColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
                x += step
            }
            var y = 0f
            while (y < size.height) {
                drawLine(lineColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
                y += step
            }
            drawRect(
                Brush.verticalGradient(listOf(p.accent.copy(alpha = 0.05f), Color.Transparent)),
                size = androidx.compose.ui.geometry.Size(size.width, 220.dp.toPx()),
            )
        }
    }
}
