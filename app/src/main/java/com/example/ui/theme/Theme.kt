package com.example.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable

private val DarkColorScheme = darkColorScheme(
  primary = TealPrimaryDark,
  onPrimary = TealOnPrimaryDark,
  primaryContainer = TealPrimaryContainerDark,
  onPrimaryContainer = TealOnPrimaryContainerDark,
  secondary = SlateSecondary,
  background = SurfaceDark,
  surface = SurfaceDark,
  surfaceContainerLow = SurfaceContainerDark,
  onBackground = OnSurfaceDark,
  onSurface = OnSurfaceDark,
  onSurfaceVariant = OnSurfaceVariantDark,
  outline = OutlineDark,
)

private val LightColorScheme = lightColorScheme(
  primary = TealPrimary,
  onPrimary = TealOnPrimary,
  primaryContainer = TealPrimaryContainer,
  onPrimaryContainer = TealOnPrimaryContainer,
  secondary = SlateSecondary,
  onSecondary = SlateOnSecondary,
  secondaryContainer = SlateSecondaryContainer,
  onSecondaryContainer = SlateOnSecondaryContainer,
  background = SurfaceLight,
  surface = SurfaceLight,
  surfaceContainerLow = SurfaceContainerLight,
  onBackground = OnSurfaceLight,
  onSurface = OnSurfaceLight,
  onSurfaceVariant = OnSurfaceVariantLight,
  outline = OutlineLight,
)

@Composable
fun ExamMakerHostTheme(
  darkTheme: Boolean = isSystemInDarkTheme(),
  content: @Composable () -> Unit,
) {
  val colorScheme = if (darkTheme) DarkColorScheme else LightColorScheme

  MaterialTheme(
    colorScheme = colorScheme,
    typography = Typography,
    content = content,
  )
}
