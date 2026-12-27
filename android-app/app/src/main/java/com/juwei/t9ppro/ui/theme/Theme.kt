package com.juwei.t9ppro.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * 对标 POWER-Z KM003C 的紧凑深色工程配色体系。
 */
object MeterColors {
    val Bg0 = Color(0xFF111317)
    val Bg1 = Color(0xFF171A20)
    val Bg2 = Color(0xFF1D2129)
    val Bg3 = Color(0xFF242934)
    val Line = Color(0xFF2A303C)
    val LineHi = Color(0xFF3B4455)

    val Text = Color(0xFFE8ECF2)
    val Text2 = Color(0xFF9AA4B2)
    val Text3 = Color(0xFF656F7F)

    val Voltage = Color(0xFFF6C945)   // POWER-Z 经典金黄
    val Current = Color(0xFF3AB8FF)   // 亮蓝
    val Power = Color(0xFFFF5C8A)     // 玫红
    val Temp = Color(0xFFFF8E3C)      // 橙色
    val Dp = Color(0xFF3DE09A)        // 翠绿
    val Dm = Color(0xFFB28CFF)        // 淡紫
    val Cc1 = Color(0xFF2AF5FF)
    val Cc2 = Color(0xFFF48FB1)

    val Online = Color(0xFF27C26C)
    val Warn = Color(0xFFFFB020)
    val Danger = Color(0xFFE05252)
    val Rec = Color(0xFFFF3B4F)
}

private val DarkScheme = darkColorScheme(
    primary = MeterColors.Voltage,
    onPrimary = Color(0xFF141106),
    secondary = MeterColors.Current,
    background = MeterColors.Bg0,
    onBackground = MeterColors.Text,
    surface = MeterColors.Bg1,
    onSurface = MeterColors.Text,
    surfaceVariant = MeterColors.Bg2,
    onSurfaceVariant = MeterColors.Text2,
    error = MeterColors.Danger
)

@Composable
fun T9PTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = DarkScheme, content = content)
}
