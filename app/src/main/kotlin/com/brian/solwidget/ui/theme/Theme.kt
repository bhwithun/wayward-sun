package com.brian.solwidget.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

object SolColors {
    val Navy = Color(0xFF0B1220)
    val Panel = Color(0xFF152036)
    val PanelAlt = Color(0xFF1C2B45)
    val TableStripe = Color(0xFF2A4163)
    val Live = Color(0xFF2EE6A6)
    val Forecast = Color(0xFFF5C542)
    val Now = Color(0x99FFFFFF)
    val Capacity = Color(0xFFD7DEEA)
    val Ink = Color(0xFFE8EEF7)
    val Muted = Color(0xFF9AA8BF)
    val Grid = Color(0x26FFFFFF)
    val TouOff = Color(0x142EE6A6)
    val TouMid = Color(0x33C9A227)
    val TouPeak = Color(0x4DE07070)
    val Temp = Color(0xFFE6E1F0)
    val TempLow = Color(0xFF4EE6E6)
    val TempHot = Color(0xFFFF8A4C)
    val Precip = Color(0x664DD0C8)
    val Buy = Color(0xFFE57FD8)
    val Sell = Color(0xFF7BD88F)
    val Setpoint = Color(0xFFFFF176)
    val CoolGap = Color(0xFF4DA3FF)
    /** House-temp line while indoor sits on target or between the auto setpoints. */
    val HouseTempOnTarget = Color(0xFFB8C2D1)
    val HeatGap = Color(0xFFFF9800)
    val HeatPump = Color(0xFF00897B)
    val AuxHeat = Color(0xFFEF5350)
    val CoolRun = Color(0xFF90CAF9)
    val House = Color(0xFFB39DDB)
}

private val DarkColorScheme = darkColorScheme(
    primary = SolColors.Forecast,
    onPrimary = Color(0xFF1A1403),
    secondary = SolColors.Live,
    onSecondary = Color(0xFF042117),
    background = SolColors.Navy,
    surface = SolColors.Panel,
    onBackground = SolColors.Ink,
    onSurface = SolColors.Ink,
    surfaceVariant = SolColors.PanelAlt,
    onSurfaceVariant = SolColors.Muted,
    error = Color(0xFFFF8A80)
)

@Composable
fun SolWidgetTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DarkColorScheme,
        typography = MaterialTheme.typography,
        content = content
    )
}
