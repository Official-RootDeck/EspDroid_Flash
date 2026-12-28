package com.rootdeck.espdroid.espdroidflash.ui.theme

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

enum class ThemeModePreference {
    SYSTEM,
    LIGHT,
    DARK
}

@Immutable
data class EspThemeTokens(
    val isDark: Boolean,
    val canvas: Color,
    val card: Color,
    val elevated: Color,
    val secondarySurface: Color,
    val accent: Color,
    val accentPressed: Color,
    val accentMuted: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val textMuted: Color,
    val textOnAccent: Color,
    val borderSubtle: Color,
    val statusSuccess: Color,
    val statusWarning: Color,
    val statusError: Color
)

private val DarkTokens = EspThemeTokens(
    isDark = true,
    canvas = BgCanvas,
    card = BgCard,
    elevated = BgElevated,
    secondarySurface = BgSecondary,
    accent = AccentCyan,
    accentPressed = AccentCyanPressed,
    accentMuted = AccentCyanMuted,
    textPrimary = TextPrimary,
    textSecondary = TextSecondary,
    textMuted = TextMuted,
    textOnAccent = TextOnAccent,
    borderSubtle = BorderSubtle,
    statusSuccess = StatusSuccess,
    statusWarning = StatusWarning,
    statusError = StatusError
)

private val LightTokens = EspThemeTokens(
    isDark = false,
    canvas = LightBackground,
    card = LightSurfaceContainerLow,
    elevated = LightSurfaceContainer,
    secondarySurface = LightSurfaceContainerHigh,
    accent = LightPrimary,
    accentPressed = LightPrimaryPressed,
    accentMuted = LightPrimaryContainer,
    textPrimary = LightOnBackground,
    textSecondary = LightOnSurfaceVariant,
    textMuted = LightDisabledText,
    textOnAccent = LightOnPrimary,
    borderSubtle = LightOutlineVariant,
    statusSuccess = LightTertiary,
    statusWarning = LightSecondary,
    statusError = LightError
)

val LocalEspThemeTokens = staticCompositionLocalOf { DarkTokens }

private val LightColors = lightColorScheme(
    primary = LightPrimary,
    onPrimary = LightOnPrimary,
    primaryContainer = LightPrimaryContainer,
    onPrimaryContainer = LightOnPrimaryContainer,
    secondary = LightSecondary,
    onSecondary = LightOnSecondary,
    secondaryContainer = LightSecondaryContainer,
    onSecondaryContainer = LightOnSecondaryContainer,
    tertiary = LightTertiary,
    onTertiary = LightOnTertiary,
    tertiaryContainer = LightTertiaryContainer,
    onTertiaryContainer = LightOnTertiaryContainer,
    background = LightBackground,
    onBackground = LightOnBackground,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceVariant,
    surfaceContainerLow = LightSurfaceContainerLow,
    surfaceContainer = LightSurfaceContainer,
    surfaceContainerHigh = LightSurfaceContainerHigh,
    outline = LightOutline,
    outlineVariant = LightOutlineVariant,
    error = LightError,
    onError = LightOnError,
    errorContainer = LightErrorContainer,
    onErrorContainer = LightOnErrorContainer
)

private val DarkColors = darkColorScheme(
    primary = DarkPrimary,
    onPrimary = DarkOnPrimary,
    primaryContainer = DarkPrimaryContainer,
    onPrimaryContainer = DarkOnPrimaryContainer,
    secondary = DarkSecondary,
    onSecondary = DarkOnSecondary,
    secondaryContainer = DarkSecondaryContainer,
    onSecondaryContainer = DarkOnSecondaryContainer,
    tertiary = DarkTertiary,
    onTertiary = DarkOnTertiary,
    tertiaryContainer = DarkTertiaryContainer,
    onTertiaryContainer = DarkOnTertiaryContainer,
    background = DarkBackground,
    onBackground = DarkOnBackground,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkOnSurfaceVariant,
    surfaceContainerLow = DarkSurfaceContainerLow,
    surfaceContainer = DarkSurfaceContainer,
    surfaceContainerHigh = DarkSurfaceContainerHigh,
    outline = DarkOutline,
    outlineVariant = DarkOutlineVariant,
    error = DarkError,
    onError = DarkOnError,
    errorContainer = DarkErrorContainer,
    onErrorContainer = DarkOnErrorContainer
)

private val AppShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(16.dp)
)

@Composable
fun resolveUseDarkTheme(themeMode: ThemeModePreference): Boolean = when (themeMode) {
    ThemeModePreference.LIGHT -> false
    ThemeModePreference.DARK -> true
    ThemeModePreference.SYSTEM -> isSystemInDarkTheme()
}

@Composable
fun EspDroidFlashTheme(
    themeMode: ThemeModePreference = ThemeModePreference.DARK,
    content: @Composable () -> Unit
) {
    val useDarkTheme = resolveUseDarkTheme(themeMode)
    val tokens = if (useDarkTheme) DarkTokens else LightTokens

    CompositionLocalProvider(LocalEspThemeTokens provides tokens) {
        MaterialTheme(
            colorScheme = if (useDarkTheme) DarkColors else LightColors,
            typography = AppTypography,
            shapes = AppShapes,
            content = content
        )
    }
}
