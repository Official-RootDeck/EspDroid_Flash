package com.rootdeck.espdroid.espdroidflash.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Speed
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.esp.flash.FlashConfig
import com.esp.flash.chips.ChipRegistry
import com.esp.flash.image.FirmwareMetadata
import com.rootdeck.espdroid.espdroidflash.domain.AppSettings
import com.rootdeck.espdroid.espdroidflash.domain.FlashCoordinatorUiState
import com.rootdeck.espdroid.espdroidflash.ui.components.BannerNotice
import com.rootdeck.espdroid.espdroidflash.ui.components.formatBytesCompact
import com.rootdeck.espdroid.espdroidflash.ui.theme.EspThemeTokens
import com.rootdeck.espdroid.espdroidflash.ui.theme.LocalEspThemeTokens
import com.rootdeck.espdroid.espdroidflash.ui.theme.MonoStyle
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    state: FlashCoordinatorUiState,
    onUpdateBaudRates: (Int, Int, Boolean) -> Unit,
    onUpdateExplicitFlashMode: (FirmwareMetadata.FlashMode?) -> Unit,
    onUpdateExplicitFlashFreq: (FirmwareMetadata.FlashFreq?) -> Unit,
    onUpdateVerificationMode: (FlashConfig.VerificationMode) -> Unit,
    onUpdateResetProfile: (FlashConfig.ResetProfile) -> Unit,
    onUpdateStubPolicy: (Boolean, Boolean) -> Unit,
    onUpdateCompression: (Boolean) -> Unit,
    onUpdateHeaderPatchMode: (FlashConfig.HeaderPatchMode) -> Unit,
    onUpdateRebootAfterFlash: (Boolean) -> Unit,
    onUpdateExplicitFlashSize: (FirmwareMetadata.FlashSize?) -> Unit,
    onClearTempCache: () -> Unit,
    onResetToDefaults: () -> Unit,
    onDismissBanner: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    val tokens = LocalEspThemeTokens.current
    val settings = state.settings

    val activeChipName = state.detectedChipInfo?.chipName ?: state.selectedBoardProfile?.chip
    val canonicalChip = remember(activeChipName) {
        activeChipName?.let { ChipRegistry.getDefault().findByName(it) }
    }
    val secureDownloadActive = state.detectedChipInfo?.isSecureDownloadModeEnabled == true
    val isRomOnlyForCurrentTarget = !settings.useStub || canonicalChip?.stubFileName == null
    val md5UnsupportedReason: String? = when {
        secureDownloadActive ->
            "MD5 is disabled because Secure Download Mode rejects SPI_FLASH_MD5."
        canonicalChip?.chipName == "ESP8266" && isRomOnlyForCurrentTarget ->
            "MD5 unavailable in ESP8266 ROM-only mode; enable RAM stub or expect VERIFICATION_UNSUPPORTED."
        canonicalChip?.chipName == "ESP32" && isRomOnlyForCurrentTarget ->
            "Classic ESP32 ROM lacks SPI_FLASH_MD5; AUTO uses chunked readback verification instead."
        else -> null
    }
    val deflateLimitationNote: String? =
        if (canonicalChip?.chipName == "ESP32" && isRomOnlyForCurrentTarget) {
            "Classic ESP32 ROM does not support deflate; transfers automatically fall back to uncompressed FLASH_BEGIN."
        } else {
            "Reduces serial transfer volume when ROM or stub supports compressed writes."
        }

    Column(
        modifier = modifier
            .fillMaxSize()
            .background(tokens.canvas)
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag("settings_scroll_container"),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 760.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!state.bannerMessage.isNullOrBlank()) {
                BannerNotice(
                    message = state.bannerMessage,
                    onDismiss = onDismissBanner,
                    modifier = Modifier.testTag("settings_banner")
                )
            }

            // Card 2: Serial Transport & Baud Rate
            SettingsSectionCard(
                tokens = tokens,
                modifier = Modifier.testTag("settings_card_serial")
            ) {
                SectionHeaderWithBadge(
                    tokens = tokens,
                    icon = Icons.Filled.Speed,
                    title = "Serial Transport & Baud Rate",
                    subtitle = "Initial ROM sync starts at 115200 bps, then switches up if supported."
                )
                Text(
                    text = "Target High-Speed Baud Rate",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.textPrimary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    AppSettings.SUPPORTED_TARGET_BAUD_RATES.forEach { baud ->
                        OptionChip(
                            tokens = tokens,
                            label = baud.toString(),
                            selected = settings.targetBaudRate == baud,
                            onClick = { onUpdateBaudRates(settings.initialBaudRate, baud, settings.autoBaudSwitch) },
                            modifier = Modifier.testTag("baud_rate_$baud")
                        )
                    }
                }
                SettingsToggleRow(
                    tokens = tokens,
                    title = "Auto-Switch to High Baud Rate",
                    subtitle = "Disable on noisy cables or fragile breadboard setups.",
                    checked = settings.autoBaudSwitch,
                    onCheckedChange = { onUpdateBaudRates(settings.initialBaudRate, settings.targetBaudRate, it) },
                    testTag = "auto_baud_switch"
                )
                Text(
                    text = "Default Reset Profile",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.textPrimary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FlashConfig.ResetProfile.entries.forEach { profile ->
                        OptionChip(
                            tokens = tokens,
                            label = profile.name,
                            selected = settings.resetProfile == profile,
                            onClick = { onUpdateResetProfile(profile) },
                            modifier = Modifier.testTag("reset_profile_${profile.name.lowercase(Locale.US)}")
                        )
                    }
                }
            }

            // Card 3: Flash Parameters & Stub Policy
            SettingsSectionCard(
                tokens = tokens,
                modifier = Modifier.testTag("settings_card_flash_policy")
            ) {
                SectionHeaderWithBadge(
                    tokens = tokens,
                    icon = Icons.Filled.Tune,
                    title = "Flash Parameters & Stub Policy"
                )
                Text(
                    text = "Flash SPI Mode",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.textPrimary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OptionChip(
                        tokens = tokens,
                        label = "Keep existing",
                        selected = settings.explicitFlashMode == null,
                        onClick = { onUpdateExplicitFlashMode(null) },
                        modifier = Modifier.testTag("spi_mode_keep")
                    )
                    FirmwareMetadata.FlashMode.entries.forEach { mode ->
                        OptionChip(
                            tokens = tokens,
                            label = mode.name,
                            selected = settings.explicitFlashMode == mode,
                            onClick = { onUpdateExplicitFlashMode(mode) },
                            modifier = Modifier.testTag("spi_mode_${mode.name.lowercase(Locale.US)}")
                        )
                    }
                }

                Text(
                    text = "Flash Clock Frequency",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.textPrimary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OptionChip(
                        tokens = tokens,
                        label = "Keep existing",
                        selected = settings.explicitFlashFreq == null,
                        onClick = { onUpdateExplicitFlashFreq(null) },
                        modifier = Modifier.testTag("flash_freq_keep")
                    )
                    FirmwareMetadata.FlashFreq.entries.forEach { freq ->
                        OptionChip(
                            tokens = tokens,
                            label = freq.label,
                            selected = settings.explicitFlashFreq == freq,
                            onClick = { onUpdateExplicitFlashFreq(freq) },
                            modifier = Modifier.testTag("flash_freq_${freq.label.lowercase(Locale.US)}")
                        )
                    }
                }

                Text(
                    text = "Post-Flash Verification Mode",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.textPrimary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FlashConfig.VerificationMode.entries.forEach { mode ->
                        val chipEnabled = if (mode == FlashConfig.VerificationMode.MD5) {
                            md5UnsupportedReason == null
                        } else {
                            true
                        }
                        OptionChip(
                            tokens = tokens,
                            label = mode.name,
                            selected = settings.verificationMode == mode,
                            enabled = chipEnabled,
                            onClick = { onUpdateVerificationMode(mode) },
                            modifier = Modifier.testTag("verify_mode_${mode.name.lowercase(Locale.US)}")
                        )
                    }
                }
                if (md5UnsupportedReason != null) {
                    Text(
                        text = md5UnsupportedReason,
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.statusWarning,
                        modifier = Modifier.testTag("verify_md5_limitation_note")
                    )
                } else if (settings.verificationMode == FlashConfig.VerificationMode.NONE) {
                    Text(
                        text = "NONE skips verification; successful writes will report NOT VERIFIED.",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.statusWarning
                    )
                }

                HorizontalDivider(color = tokens.borderSubtle, thickness = 1.dp)

                SettingsToggleRow(
                    tokens = tokens,
                    title = "Use RAM Flasher Stub When Bundled",
                    subtitle = "Uses SHA-256 verified espressif/esp-flasher-stub v2.0.0 stubs only when validated for the target.",
                    checked = settings.useStub,
                    onCheckedChange = { onUpdateStubPolicy(it, settings.allowRomFallback) },
                    testTag = "use_stub_switch"
                )
                SettingsToggleRow(
                    tokens = tokens,
                    title = "Allow ROM-Only Fallback",
                    subtitle = "Fallback is allowed only when the target chip's ROM bootloader commands are supported.",
                    checked = settings.allowRomFallback,
                    onCheckedChange = { onUpdateStubPolicy(settings.useStub, it) },
                    testTag = "allow_rom_fallback_switch"
                )
                SettingsToggleRow(
                    tokens = tokens,
                    title = "Zlib Compressed Transfer (ESP_FLASH_DEFL)",
                    subtitle = deflateLimitationNote,
                    checked = settings.useCompression,
                    onCheckedChange = onUpdateCompression,
                    testTag = "use_compression_switch"
                )
                SettingsToggleRow(
                    tokens = tokens,
                    title = "Hard-Reset After Flash Completion",
                    subtitle = "Pulses RTS / issues RUN_USER_CODE when finished.",
                    checked = settings.rebootAfterFlash,
                    onCheckedChange = onUpdateRebootAfterFlash,
                    testTag = "reboot_after_flash_switch"
                )

                Text(
                    text = "Bootloader Header Patching",
                    style = MaterialTheme.typography.bodyMedium,
                    color = tokens.textPrimary
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    FlashConfig.HeaderPatchMode.entries.forEach { mode ->
                        OptionChip(
                            tokens = tokens,
                            label = mode.name,
                            selected = settings.headerPatchMode == mode,
                            onClick = { onUpdateHeaderPatchMode(mode) },
                            modifier = Modifier.testTag("header_patch_${mode.name.lowercase(Locale.US)}")
                        )
                    }
                }
                Text(
                    text = "Security notice: Secure Boot signed or flash-encrypted images automatically block header patching.",
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.textSecondary
                )
            }

            // Card 4: SPI Flash Size & Temporary Cache
            SettingsSectionCard(
                tokens = tokens,
                modifier = Modifier.testTag("settings_card_cache")
            ) {
                SectionHeaderWithBadge(
                    tokens = tokens,
                    icon = Icons.Filled.Memory,
                    title = "SPI Flash Size & Temporary Cache"
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OptionChip(
                        tokens = tokens,
                        label = "Auto JEDEC Detect",
                        selected = settings.explicitFlashSize == null,
                        onClick = { onUpdateExplicitFlashSize(null) },
                        modifier = Modifier.testTag("flash_size_auto")
                    )
                    AppSettings.SETTINGS_VISIBLE_FLASH_SIZES.forEach { sz ->
                        OptionChip(
                            tokens = tokens,
                            label = sz.label,
                            selected = settings.explicitFlashSize == sz,
                            onClick = { onUpdateExplicitFlashSize(sz) },
                            modifier = Modifier.testTag("flash_size_${sz.label.lowercase(Locale.US)}")
                        )
                    }
                }

                HorizontalDivider(color = tokens.borderSubtle, thickness = 1.dp)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .padding(end = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Text(
                            text = "Temp Buffer Cache: ${formatBytesCompact(state.cacheBytesUsed)}",
                            style = MaterialTheme.typography.bodyMedium,
                            color = tokens.textPrimary,
                            modifier = Modifier.testTag("temp_cache_summary")
                        )
                        Text(
                            text = if (state.availableCacheBytes >= 0L) {
                                "Available: ${formatBytesCompact(state.availableCacheBytes)}"
                            } else {
                                "Available: Unavailable"
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = tokens.textSecondary,
                            modifier = Modifier.testTag("available_cache_summary")
                        )
                    }
                    OutlinedButton(
                        onClick = onClearTempCache,
                        enabled = !state.session.isRunning,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, tokens.borderSubtle),
                        colors = ButtonDefaults.outlinedButtonColors(
                            containerColor = tokens.elevated,
                            contentColor = tokens.textPrimary,
                            disabledContainerColor = tokens.card,
                            disabledContentColor = tokens.textMuted
                        ),
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("clear_cache_button")
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CleaningServices,
                            contentDescription = null,
                            tint = if (state.session.isRunning) tokens.textMuted else tokens.accent,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "Clear Cache",
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Medium
                        )
                    }
                }
                if (state.session.isRunning) {
                    Text(
                        text = "Clear Cache is disabled while a flash, verify, or erase operation is active.",
                        style = MaterialTheme.typography.bodySmall,
                        color = tokens.statusWarning
                    )
                }

                OutlinedButton(
                    onClick = onResetToDefaults,
                    modifier = Modifier
                        .fillMaxWidth()
                        .minimumInteractiveComponentSize()
                        .testTag("settings_reset_defaults_button"),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, tokens.borderSubtle),
                    colors = ButtonDefaults.outlinedButtonColors(
                        containerColor = tokens.elevated,
                        contentColor = tokens.accent
                    ),
                    contentPadding = PaddingValues(vertical = 11.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        tint = tokens.accent,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = "Reset Flash Options to Safe Defaults",
                        fontSize = 13.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                }
            }

            Spacer(Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SettingsSectionCard(
    tokens: EspThemeTokens,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = tokens.card,
        border = BorderStroke(1.dp, tokens.borderSubtle)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            content = content
        )
    }
}

@Composable
private fun SectionHeaderWithBadge(
    tokens: EspThemeTokens,
    icon: ImageVector,
    title: String,
    subtitle: String? = null
) {
    Row(
        verticalAlignment = Alignment.Top,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(tokens.accentMuted),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = tokens.accent,
                modifier = Modifier.size(18.dp)
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                color = tokens.textPrimary
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.textSecondary
                )
            }
        }
    }
}

@Composable
private fun OptionChip(
    tokens: EspThemeTokens,
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true
) {
    val bgColor = when {
        !enabled -> tokens.card
        selected -> tokens.accent
        else -> tokens.elevated
    }
    val textColor = when {
        !enabled -> tokens.textMuted
        selected -> tokens.textOnAccent
        else -> tokens.textSecondary
    }
    val borderColor = when {
        !enabled -> tokens.borderSubtle
        selected -> tokens.accent
        else -> tokens.borderSubtle
    }

    Box(
        modifier = modifier
            .heightIn(min = 36.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(bgColor)
            .border(1.dp, borderColor, RoundedCornerShape(8.dp))
            .alpha(if (enabled) 1f else 0.5f)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick
            )
            .padding(horizontal = 12.dp, vertical = 7.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
            color = textColor,
            maxLines = 1
        )
    }
}

@Composable
private fun SettingsToggleRow(
    tokens: EspThemeTokens,
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                color = tokens.textPrimary
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = tokens.textSecondary
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = tokens.canvas,
                checkedTrackColor = tokens.accent,
                uncheckedThumbColor = tokens.textSecondary,
                uncheckedTrackColor = tokens.elevated,
                uncheckedBorderColor = tokens.borderSubtle
            ),
            modifier = Modifier.testTag(testTag)
        )
    }
}
