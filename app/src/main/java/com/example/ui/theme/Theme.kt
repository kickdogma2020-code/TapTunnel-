package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

private val DarkColorScheme = darkColorScheme(
  primary = ElectricCyan,
  onPrimary = ObsidianBg,
  primaryContainer = ObsidianSurfaceHighest,
  onPrimaryContainer = ElectricCyan,
  secondary = EmeraldSignal,
  onSecondary = ObsidianBg,
  secondaryContainer = Color(0xFF0A2E20),
  onSecondaryContainer = EmeraldSignal,
  tertiary = AmberPulse,
  onTertiary = ObsidianBg,
  background = ObsidianBg,
  onBackground = SlateTextPrimary,
  surface = ObsidianSurface,
  onSurface = SlateTextPrimary,
  surfaceVariant = ObsidianSurfaceHigh,
  onSurfaceVariant = SlateTextSecondary,
  surfaceContainer = ObsidianSurfaceHigh,
  surfaceContainerHigh = ObsidianSurfaceHighest,
  outline = ObsidianOutline,
  error = CoralAlert,
  onError = ObsidianBg,
)

private val LightColorScheme = lightColorScheme(
  primary = CobaltPrimary,
  onPrimary = Color.White,
  primaryContainer = Color(0xFFD6ECFF),
  onPrimaryContainer = CobaltPrimary,
  secondary = EmeraldLight,
  onSecondary = Color.White,
  secondaryContainer = Color(0xFFD4F5E3),
  onSecondaryContainer = EmeraldLight,
  tertiary = AmberPulse,
  onTertiary = Color.Black,
  background = IceBg,
  onBackground = LightTextPrimary,
  surface = IceSurface,
  onSurface = LightTextPrimary,
  surfaceVariant = IceSurfaceHigh,
  onSurfaceVariant = LightTextSecondary,
  surfaceContainer = IceSurfaceHigh,
  surfaceContainerHigh = Color(0xFFDAE6F2),
  outline = IceOutline,
  error = CoralAlert,
  onError = Color.White,
)

private val TapTunnelShapes = Shapes(
  small = RoundedCornerShape(12.dp),
  medium = RoundedCornerShape(18.dp),
  large = RoundedCornerShape(24.dp),
  extraLarge = RoundedCornerShape(32.dp),
)

@Composable
fun TapTunnelTheme(
  darkTheme: Boolean = true,
  content: @Composable () -> Unit,
) {
  val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

  MaterialTheme(
    colorScheme = colorScheme,
    typography = Typography,
    shapes = TapTunnelShapes,
    content = content,
  )
}
