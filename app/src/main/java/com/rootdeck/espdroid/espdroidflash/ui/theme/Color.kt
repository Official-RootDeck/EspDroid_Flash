package com.rootdeck.espdroid.espdroidflash.ui.theme

import androidx.compose.ui.graphics.Color

// Canonical Dark Engineering & OLED Palette (espdroidsettings.txt / settins.png)
val BgCanvas = Color(0xFF07111B)        // Deep OLED dark canvas
val BgCard = Color(0xFF0D1B28)          // Card surface
val BgElevated = Color(0xFF112433)      // Unselected chip / elevated surface
val BgSecondary = Color(0xFF162B3A)     // Icon badge / subtle container

val AccentCyan = Color(0xFF36C5D8)      // Active chip fill & switch track
val AccentCyanPressed = Color(0xFF218DA5)
val AccentCyanMuted = Color(0xFF13333E) // Icon pill background

val TextPrimary = Color(0xFFE4EDF3)     // Headings & primary labels
val TextSecondary = Color(0xFF9BAFBD)   // Descriptions & unselected chip text
val TextMuted = Color(0xFF728694)       // Subtitles & metadata
val TextOnAccent = Color(0xFF06161D)    // High-contrast dark text on cyan chips

val BorderSubtle = Color(0xFF263B4A)    // Card & chip borders
val StatusSuccess = Color(0xFF57C98A)
val StatusWarning = Color(0xFFE8B76A)
val StatusError = Color(0xFFD96C70)

// Material 3 Dark Role Mapping
val DarkBackground = BgCanvas
val DarkOnBackground = TextPrimary
val DarkSurface = BgCanvas
val DarkOnSurface = TextPrimary
val DarkSurfaceContainerLow = BgCard
val DarkSurfaceContainer = BgElevated
val DarkSurfaceContainerHigh = BgSecondary
val DarkSurfaceVariant = BgElevated
val DarkOnSurfaceVariant = TextSecondary
val DarkDisabledText = TextMuted
val DarkOutline = BorderSubtle
val DarkOutlineVariant = BorderSubtle

val DarkPrimary = AccentCyan
val DarkPrimaryPressed = AccentCyanPressed
val DarkOnPrimary = TextOnAccent
val DarkPrimaryContainer = AccentCyanMuted
val DarkOnPrimaryContainer = TextPrimary

val DarkSecondary = StatusWarning
val DarkOnSecondary = Color(0xFF261A04)
val DarkSecondaryContainer = Color(0xFF2B2110)
val DarkOnSecondaryContainer = Color(0xFFF7DFB0)

val DarkTertiary = StatusSuccess
val DarkOnTertiary = Color(0xFF052414)
val DarkTertiaryContainer = Color(0xFF102A1E)
val DarkOnTertiaryContainer = Color(0xFFCFF5E5)

val DarkError = StatusError
val DarkOnError = Color(0xFF2B080A)
val DarkErrorContainer = Color(0xFF2F1418)
val DarkOnErrorContainer = Color(0xFFFFD8D6)

// Genuine High-Contrast Light Engineering Palette
val LightPrimary = Color(0xFF0E7D90)
val LightPrimaryPressed = Color(0xFF0A6070)
val LightOnPrimary = Color(0xFFFFFFFF)
val LightPrimaryContainer = Color(0xFFD1F2F7)
val LightOnPrimaryContainer = Color(0xFF062930)

val LightSecondary = Color(0xFF8B5D0D)
val LightOnSecondary = Color(0xFFFFFFFF)
val LightSecondaryContainer = Color(0xFFFBE9C6)
val LightOnSecondaryContainer = Color(0xFF2B1B00)

val LightTertiary = Color(0xFF197B4B)
val LightOnTertiary = Color(0xFFFFFFFF)
val LightTertiaryContainer = Color(0xFFD3F3E0)
val LightOnTertiaryContainer = Color(0xFF062414)

val LightBackground = Color(0xFFF3F7FA)
val LightOnBackground = Color(0xFF0B1824)
val LightSurface = Color(0xFFF3F7FA)
val LightOnSurface = Color(0xFF0B1824)
val LightSurfaceVariant = Color(0xFFE4EEF3)
val LightOnSurfaceVariant = Color(0xFF425666)
val LightDisabledText = Color(0xFF6B7D8C)
val LightSurfaceContainerLow = Color(0xFFFFFFFF)
val LightSurfaceContainer = Color(0xFFEAF1F6)
val LightSurfaceContainerHigh = Color(0xFFDFEAEE)
val LightOutline = Color(0xFF5D7485)
val LightOutlineVariant = Color(0xFFC5D3DC)

val LightError = Color(0xFFB3262E)
val LightOnError = Color(0xFFFFFFFF)
val LightErrorContainer = Color(0xFFFCE2E3)
val LightOnErrorContainer = Color(0xFF410408)

// Semantic Hardware Accents
val MutedSlate = TextSecondary
val StatusVerifiedGreen = StatusSuccess
val StatusWarningAmber = StatusWarning
val StatusErrorRed = StatusError
