package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

@Immutable
data class StudioExtendedColors(
    val border: Color = ObsidianBorder,
    val borderStrong: Color = ObsidianBorderStrong,
    val surfaceElevated: Color = ObsidianSurfaceElevated,
    val emerald: Color = SpotifyEmerald,
    val emeraldContainer: Color = SpotifyEmeraldDim,
    val amber: Color = AmberAccent,
    val amberContainer: Color = AmberContainer,
    val rose: Color = RoseAccent,
    val roseContainer: Color = RoseContainer,
    val sky: Color = SkyAccent,
    val skyContainer: Color = SkyContainer,
    val violet: Color = VioletAccent,
    val violetContainer: Color = VioletContainer,
    val muted: Color = ForegroundMuted,
)

val LocalStudioColors = staticCompositionLocalOf { StudioExtendedColors() }

private val ObsidianColorScheme = darkColorScheme(
    primary = SpotifyEmerald,
    onPrimary = OnEmerald,
    primaryContainer = SpotifyEmeraldDim,
    onPrimaryContainer = SpotifyEmerald,
    secondary = SkyAccent,
    onSecondary = ObsidianBackground,
    secondaryContainer = SkyContainer,
    onSecondaryContainer = SkyAccent,
    tertiary = VioletAccent,
    onTertiary = ObsidianBackground,
    tertiaryContainer = VioletContainer,
    onTertiaryContainer = VioletAccent,
    background = ObsidianBackground,
    onBackground = ForegroundPrimary,
    surface = ObsidianSurface,
    onSurface = ForegroundPrimary,
    surfaceVariant = ObsidianSurfaceElevated,
    onSurfaceVariant = ForegroundSecondary,
    surfaceContainerLowest = ObsidianBackground,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianSurface,
    surfaceContainerHigh = ObsidianSurfaceElevated,
    surfaceContainerHighest = ObsidianSurfaceHighest,
    outline = ObsidianBorderStrong,
    outlineVariant = ObsidianBorder,
    error = DestructiveRed,
    onError = ForegroundPrimary,
    errorContainer = DestructiveContainer,
    onErrorContainer = DestructiveRed,
)

private val StudioShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(18.dp),
    extraLarge = RoundedCornerShape(24.dp),
)

@Composable
fun SpotifyRankerTheme(
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalStudioColors provides StudioExtendedColors()) {
        MaterialTheme(
            colorScheme = ObsidianColorScheme,
            typography = AppTypography,
            shapes = StudioShapes,
            content = content,
        )
    }
}
