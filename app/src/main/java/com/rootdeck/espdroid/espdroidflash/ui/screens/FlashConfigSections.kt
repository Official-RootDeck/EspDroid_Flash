package com.rootdeck.espdroid.espdroidflash.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.esp.flash.FlashConfig
import com.esp.flash.chips.ChipRegistry
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.usb.UsbDeviceInfo
import com.esp.flash.util.FlashLogger
import com.rootdeck.espdroid.espdroidflash.domain.BoardProfile
import com.rootdeck.espdroid.espdroidflash.domain.FlashCoordinatorUiState
import com.rootdeck.espdroid.espdroidflash.ui.components.StatusBadge
import com.rootdeck.espdroid.espdroidflash.ui.components.StatusTone
import com.rootdeck.espdroid.espdroidflash.ui.components.formatBytesCompact
import com.rootdeck.espdroid.espdroidflash.ui.theme.MonoStyle

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AdvancedFlashSettingsAccordion(
    state: FlashCoordinatorUiState,
    selectedBoard: BoardProfile?,
    onUpdateExplicitFlashMode: (FirmwareMetadata.FlashMode?) -> Unit,
    onUpdateExplicitFlashFreq: (FirmwareMetadata.FlashFreq?) -> Unit,
    onUpdateExplicitFlashSize: (FirmwareMetadata.FlashSize?) -> Unit,
    onUpdateVerificationMode: (FlashConfig.VerificationMode) -> Unit,
    onUpdateHeaderPatchMode: (FlashConfig.HeaderPatchMode) -> Unit,
    onUpdateBaudRates: (Int, Int, Boolean) -> Unit,
    onUpdateResetProfile: (FlashConfig.ResetProfile) -> Unit,
    onUpdateStubPolicy: (Boolean, Boolean) -> Unit,
    onToggleIncludeCompiledPartitionTable: (Boolean) -> Unit,
    onUpdatePartitionTableOffsetHex: (String) -> Unit,
    onResetToDefaults: () -> Unit,
    onRequestEraseAll: () -> Unit,
    onPulseManualReset: (Boolean) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val settings = state.settings
    var expanded by rememberSaveable { mutableStateOf(false) }

    val isEsp8266Selected = selectedBoard != null &&
        ChipRegistry.normalizeName(selectedBoard.chip) == "ESP8266"

    Surface(
        color = cs.surfaceContainerLow,
        border = BorderStroke(1.dp, cs.outlineVariant),
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .minimumInteractiveComponentSize()
                    .padding(horizontal = 16.dp, vertical = 14.dp)
                    .testTag("advanced_settings_toggle"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Tune,
                        contentDescription = null,
                        tint = cs.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "Advanced flash settings",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = cs.onSurface
                        )
                        Text(
                            text = "${settings.targetBaudRate} bps · ${if (settings.useStub) "RAM Stub" else "ROM"} · Verify ${settings.verificationMode.name}",
                            style = MonoStyle,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "Collapse advanced flash settings" else "Expand advanced flash settings",
                    tint = cs.onSurfaceVariant
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 16.dp)
                        .testTag("advanced_settings_content"),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    HorizontalDivider(color = cs.outlineVariant)

                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CompactDropdownSelector(
                            label = "Flash mode",
                            selectedText = settings.explicitFlashMode?.name ?: "Keep existing",
                            options = listOf<FirmwareMetadata.FlashMode?>(null) + FirmwareMetadata.FlashMode.entries,
                            optionLabel = { it?.name ?: "Keep existing" },
                            onSelect = onUpdateExplicitFlashMode,
                            testTag = "flash_mode_dropdown"
                        )
                        CompactDropdownSelector(
                            label = "SPI speed",
                            selectedText = settings.explicitFlashFreq?.label ?: "Keep existing",
                            options = listOf<FirmwareMetadata.FlashFreq?>(null) + FirmwareMetadata.FlashFreq.entries,
                            optionLabel = { it?.label ?: "Keep existing" },
                            onSelect = onUpdateExplicitFlashFreq,
                            testTag = "flash_freq_dropdown"
                        )
                        CompactDropdownSelector(
                            label = selectedBoard?.let { "Flash size (${it.flashSizeMb} MB ref)" } ?: "Flash size",
                            selectedText = settings.explicitFlashSize?.label ?: "Auto JEDEC",
                            options = listOf<FirmwareMetadata.FlashSize?>(null) + FirmwareMetadata.FlashSize.entries,
                            optionLabel = { it?.label ?: "Auto JEDEC" },
                            onSelect = onUpdateExplicitFlashSize,
                            testTag = "flash_size_dropdown"
                        )
                        CompactDropdownSelector(
                            label = "Target baud",
                            selectedText = "${settings.targetBaudRate} bps",
                            options = listOf(115200, 230400, 460800, 921600),
                            optionLabel = { "$it bps" },
                            onSelect = { baud -> onUpdateBaudRates(115200, baud, baud > 115200) },
                            testTag = "baud_rate_dropdown"
                        )
                        val verificationOptions = if (isEsp8266Selected && !settings.useStub) {
                            listOf(FlashConfig.VerificationMode.AUTO, FlashConfig.VerificationMode.NONE)
                        } else {
                            FlashConfig.VerificationMode.entries
                        }
                        CompactDropdownSelector(
                            label = "Verification",
                            selectedText = settings.verificationMode.name,
                            options = verificationOptions,
                            optionLabel = { it.name },
                            onSelect = onUpdateVerificationMode,
                            testTag = "verification_mode_dropdown"
                        )
                        CompactDropdownSelector(
                            label = "Header patch",
                            selectedText = if (settings.headerPatchMode == FlashConfig.HeaderPatchMode.AUTO) "AUTO" else "DISABLED (Keep)",
                            options = FlashConfig.HeaderPatchMode.entries,
                            optionLabel = { if (it == FlashConfig.HeaderPatchMode.AUTO) "AUTO" else "DISABLED (Keep)" },
                            onSelect = onUpdateHeaderPatchMode,
                            testTag = "header_patch_dropdown"
                        )
                        CompactDropdownSelector(
                            label = "Reset profile",
                            selectedText = settings.resetProfile.name,
                            options = FlashConfig.ResetProfile.entries,
                            optionLabel = { it.name },
                            onSelect = onUpdateResetProfile,
                            testTag = "reset_profile_dropdown"
                        )
                    }

                    if (settings.verificationMode == FlashConfig.VerificationMode.NONE) {
                        Text(
                            text = "Verification disabled — result will report NOT VERIFIED.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.secondary
                        )
                    } else if (isEsp8266Selected && !settings.useStub) {
                        Text(
                            text = "ESP8266 ROM bootloader does not support SPI_FLASH_MD5 verification without RAM stub.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.secondary
                        )
                    }

                    OutlinedTextField(
                        value = state.partitionTableOffsetHex,
                        onValueChange = onUpdatePartitionTableOffsetHex,
                        label = { Text("Partition table offset") },
                        textStyle = MonoStyle,
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedContainerColor = cs.surfaceContainerHigh,
                            unfocusedContainerColor = cs.surfaceContainerHigh,
                            focusedBorderColor = cs.outline,
                            unfocusedBorderColor = cs.outlineVariant
                        ),
                        keyboardOptions = KeyboardOptions(
                            capitalization = KeyboardCapitalization.Characters,
                            autoCorrectEnabled = false,
                            keyboardType = KeyboardType.Ascii
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("partition_table_offset_input")
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Include compiled partition table", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "Compiles the loaded CSV into partition-table.bin during flash.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.includeCompiledPartitionTable,
                            onCheckedChange = onToggleIncludeCompiledPartitionTable,
                            modifier = Modifier.testTag("include_compiled_pt_switch")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Use RAM stub", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "Uses SHA-256 verified flasher stub when available.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.useStub,
                            onCheckedChange = { onUpdateStubPolicy(it, settings.allowRomFallback) },
                            modifier = Modifier.testTag("use_stub_switch")
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text("Allow ROM-only fallback", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "Uses built-in ROM bootloader commands when no stub matches.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = settings.allowRomFallback,
                            onCheckedChange = { onUpdateStubPolicy(settings.useStub, it) },
                            modifier = Modifier.testTag("allow_rom_fallback_switch")
                        )
                    }

                    OutlinedButton(
                        onClick = onResetToDefaults,
                        border = BorderStroke(1.dp, cs.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .minimumInteractiveComponentSize()
                            .testTag("reset_defaults_button")
                    ) {
                        Icon(Icons.Filled.RestartAlt, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Restore defaults")
                    }

                    HorizontalDivider(color = cs.outlineVariant)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = "Manual DTR / RTS Recovery",
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurface
                            )
                            Text(
                                text = "Send an explicit EN or BOOT+EN pulse to recover stuck targets.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedButton(
                                onClick = { onPulseManualReset(false) },
                                enabled = state.selectedDevice != null && !state.session.isRunning,
                                border = BorderStroke(1.dp, cs.outlineVariant),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("pulse_en_button")
                            ) {
                                Text("Pulse EN")
                            }
                            OutlinedButton(
                                onClick = { onPulseManualReset(true) },
                                enabled = state.selectedDevice != null && !state.session.isRunning,
                                border = BorderStroke(1.dp, cs.outline),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("pulse_boot_en_button")
                            ) {
                                Text("Pulse BOOT+EN")
                            }
                        }
                    }

                    HorizontalDivider(color = cs.outlineVariant)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(
                                text = "Maintenance · Erase SPI Flash",
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurface
                            )
                            Text(
                                text = "Wipes entire flash independently. Confirmation required.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                        OutlinedButton(
                            onClick = onRequestEraseAll,
                            enabled = state.selectedDevice != null && !state.session.isRunning,
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.error),
                            border = BorderStroke(1.dp, cs.error.copy(alpha = 0.7f)),
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("erase_all_button")
                        ) {
                            Icon(Icons.Filled.DeleteForever, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Erase All")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun <T> CompactDropdownSelector(
    label: String,
    selectedText: String,
    options: List<T>,
    optionLabel: (T) -> String,
    onSelect: (T) -> Unit,
    testTag: String
) {
    val cs = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }

    Box {
        OutlinedButton(
            onClick = { expanded = true },
            border = BorderStroke(1.dp, cs.outlineVariant),
            colors = ButtonDefaults.outlinedButtonColors(
                containerColor = cs.surfaceContainerHigh,
                contentColor = cs.onSurface
            ),
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag(testTag)
        ) {
            Column(horizontalAlignment = Alignment.Start) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    color = cs.onSurfaceVariant
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = selectedText,
                        style = MonoStyle,
                        color = cs.onSurface
                    )
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = Icons.Filled.ArrowDropDown,
                        contentDescription = null,
                        tint = cs.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            options.forEach { option ->
                DropdownMenuItem(
                    text = { Text(optionLabel(option), style = MonoStyle) },
                    onClick = {
                        expanded = false
                        onSelect(option)
                    }
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UsbDeviceSection(
    state: FlashCoordinatorUiState,
    selectedBoard: BoardProfile?,
    onRefreshDevices: () -> Unit,
    onSelectDevice: (UsbDeviceInfo) -> Unit,
    onRequestPermission: (UsbDeviceInfo) -> Unit,
    onIdentifyChip: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme

    Surface(
        color = cs.surfaceContainerLow,
        border = BorderStroke(1.dp, cs.outlineVariant),
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Usb,
                        contentDescription = null,
                        tint = cs.primary,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = "USB device",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface
                    )
                }
                TextButton(
                    onClick = onRefreshDevices,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("usb_refresh_button")
                ) {
                    Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Refresh")
                }
            }

            if (!state.usbHostSupported) {
                Text(
                    text = "USB OTG Host is not supported by this Android device.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.error,
                    modifier = Modifier.testTag("usb_status_text")
                )
            } else if (state.connectedDevices.isEmpty()) {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = "Not connected",
                        style = MaterialTheme.typography.titleSmall,
                        color = cs.secondary,
                        modifier = Modifier.testTag("usb_status_text")
                    )
                    Text(
                        text = "Connect the ESP board using a USB OTG adapter, then tap Refresh.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            } else {
                state.connectedDevices.forEachIndexed { idx, dev ->
                    val isSelected = state.selectedDevice?.uniquePortKey == dev.uniquePortKey
                    Surface(
                        color = if (isSelected) cs.primaryContainer else cs.surfaceContainerHigh,
                        border = BorderStroke(1.dp, if (isSelected) cs.outline else cs.outlineVariant),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onSelectDevice(dev) }
                            .testTag("usb_device_card_$idx")
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = if (dev.hasPermission()) "Connected · ${dev.displayLabel}" else "Waiting for permission · ${dev.displayLabel}",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = if (dev.hasPermission()) cs.tertiary else cs.secondary,
                                    modifier = Modifier
                                        .weight(1f)
                                        .then(if (isSelected) Modifier.testTag("usb_status_text") else Modifier)
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = String.format("%04X:%04X", dev.vendorId, dev.productId),
                                    style = MonoStyle,
                                    color = cs.onSurfaceVariant
                                )
                            }
                            if (isSelected) {
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    if (!dev.hasPermission()) {
                                        OutlinedButton(
                                            onClick = { onRequestPermission(dev) },
                                            border = BorderStroke(1.dp, cs.outline),
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .testTag("usb_grant_permission_button")
                                        ) {
                                            Icon(Icons.Filled.Security, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Connect")
                                        }
                                    } else {
                                        OutlinedButton(
                                            onClick = onIdentifyChip,
                                            enabled = !state.session.isRunning,
                                            border = BorderStroke(1.dp, cs.outlineVariant),
                                            modifier = Modifier
                                                .minimumInteractiveComponentSize()
                                                .testTag("identify_chip_button")
                                        ) {
                                            Icon(Icons.Filled.Memory, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Identify chip")
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }

            state.detectedChipInfo?.let { chip ->
                val matchesSelected = selectedBoard != null &&
                    ChipRegistry.normalizeName(chip.chipName) == ChipRegistry.normalizeName(selectedBoard.chip)
                val flashText = if (chip.isFlashSizeReliable) {
                    formatBytesCompact(chip.detectedFlashSizeBytes)
                } else {
                    "flash unprobed"
                }
                val revText = if (chip.chipRevision >= 0) " · rev ${chip.chipRevision}" else ""
                StatusBadge(
                    label = if (matchesSelected) {
                        "Detected: ${chip.chipName}$revText · $flashText"
                    } else {
                        "Mismatch: ${chip.chipName}$revText (board expects ${selectedBoard?.chip ?: "?"})"
                    },
                    icon = if (matchesSelected) Icons.Filled.CheckCircle else Icons.Filled.Warning,
                    tone = if (matchesSelected) StatusTone.SUCCESS else StatusTone.ERROR
                )
            }
        }
    }
}

@Composable
fun CollapsibleConfigLogsSection(
    logs: List<FlashLogger.LogEntry>,
    onOpenFullLogs: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    var expanded by rememberSaveable { mutableStateOf(false) }

    Surface(
        color = cs.surfaceContainerLow,
        border = BorderStroke(1.dp, cs.outlineVariant),
        shape = MaterialTheme.shapes.medium,
        modifier = modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = !expanded }
                    .minimumInteractiveComponentSize()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag("config_logs_accordion_toggle"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(Icons.Filled.Terminal, contentDescription = null, tint = cs.primary, modifier = Modifier.size(18.dp))
                    Text(
                        text = "Session logs (${logs.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "Collapse logs" else "Expand logs",
                    tint = cs.onSurfaceVariant
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 12.dp)
                        .testTag("config_logs_accordion_content"),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    HorizontalDivider(color = cs.outlineVariant)
                    if (onOpenFullLogs != null) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(
                                onClick = onOpenFullLogs,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("open_full_logs_button")
                            ) {
                                Text("Open log viewer")
                            }
                        }
                    }
                    logs.takeLast(40).asReversed().forEach { entry ->
                        Text(
                            text = "[${entry.level.name}] [${entry.category}] ${entry.message}",
                            style = MonoStyle,
                            color = when (entry.level) {
                                FlashLogger.Level.ERROR -> cs.error
                                FlashLogger.Level.WARN -> cs.secondary
                                else -> cs.onSurfaceVariant
                            }
                        )
                    }
                }
            }
        }
    }
}
