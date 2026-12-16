package io.github.q1029436821.dexcar.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.q1029436821.dexcar.ui.theme.ElectricCyan
import io.github.q1029436821.dexcar.ui.theme.LocalAppPalette
import io.github.q1029436821.dexcar.ui.theme.LocalGlass

/**
 * DexCar 平面卡片修饰符：实色底 + 1px 描边 + 小圆角。
 * 旧版本这里是毛玻璃 + 渐变描边 + BlurMaskFilter 辉光；已整体替换为扁平车机风格，
 * 保留函数名与参数以免大范围改动调用点。
 */
@Composable
fun Modifier.glassPanel(
    cornerRadius: Dp = LocalGlass.current.cornerRadius,
    glow: Boolean = false,
    glowColor: Color = LocalGlass.current.glowColor,
): Modifier {
    val p = LocalAppPalette.current
    val shape = RoundedCornerShape(cornerRadius)
    return this
        .clip(shape)
        .background(p.panel)
        .border(1.dp, if (glow) p.accent.copy(alpha = 0.45f) else p.outline, shape)
}

/** 平面信息卡：实色底、1px 描边、圆角 14dp。 */
@Composable
fun GlassPanel(
    modifier: Modifier = Modifier,
    cornerRadius: Dp = LocalGlass.current.cornerRadius,
    glow: Boolean = false,
    glowColor: Color = LocalGlass.current.glowColor,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.glassPanel(cornerRadius = cornerRadius, glow = glow, glowColor = glowColor)
            .padding(contentPadding),
        content = content,
    )
}

/** 等宽大写章节号标签，作为极简界面的层级标识。 */
@Composable
fun SectionLabel(text: String, modifier: Modifier = Modifier) {
    val accent = ElectricCyan
    Row(
        modifier = modifier.padding(start = 2.dp, top = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Canvas(modifier = Modifier.size(width = 14.dp, height = 2.dp)) {
            drawRect(accent)
        }
        Spacer(Modifier.width(8.dp))
        Text(
            text = text,
            style = MaterialTheme.typography.labelMedium.copy(
                fontFamily = FontFamily.Monospace,
                letterSpacing = 1.4.sp,
                fontWeight = FontWeight.Bold,
            ),
            color = accent,
        )
    }
}

/** 大号扁平按钮：实心强调色 / 描边两种，最小高度 54dp。 */
@Composable
fun CapsuleButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    filled: Boolean = true,
    containerColor: Color = ElectricCyan,
    contentColor: Color = Color.Unspecified,
    borderColor: Color = ElectricCyan,
    leadingIcon: ImageVector? = null,
    horizontalPadding: Dp = 20.dp,
) {
    val p = LocalAppPalette.current
    val shape = RoundedCornerShape(10.dp)
    val resolvedContent = if (contentColor == Color.Unspecified) {
        if (filled) p.onAccent else containerColor
    } else {
        contentColor
    }
    val tint = resolvedContent.copy(alpha = if (enabled) 1f else 0.38f)
    val borderTint = borderColor.copy(alpha = if (enabled) 1f else 0.35f)
    Row(
        modifier = modifier
            .heightIn(min = 54.dp)
            .clip(shape)
            .then(if (filled) Modifier.background(containerColor.copy(alpha = if (enabled) 1f else 0.35f)) else Modifier)
            .border(1.5.dp, if (filled) Color.Transparent else borderTint, shape)
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = horizontalPadding),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            Icon(
                imageVector = leadingIcon,
                contentDescription = null,
                tint = tint,
                modifier = Modifier.size(20.dp),
            )
            Spacer(modifier = Modifier.width(10.dp))
        }
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge.copy(
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                letterSpacing = 1.2.sp,
            ),
            color = tint,
            maxLines = 1,
        )
    }
}

/** 状态指示点：外圈低透明度光晕 + 实心内核。 */
@Composable
fun StatusDot(color: Color, modifier: Modifier = Modifier, dotSize: Dp = 8.dp) {
    Canvas(modifier = modifier.size(dotSize)) {
        drawCircle(color = color.copy(alpha = 0.24f))
        drawCircle(color = color, radius = dotSize.toPx() / 3.2f)
    }
}
