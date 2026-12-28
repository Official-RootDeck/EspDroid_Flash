package com.rootdeck.espdroid.espdroidflash.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ListAlt
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.ListAlt
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.esp.flash.FlashConfig
import com.esp.flash.image.FirmwareMetadata
import com.esp.flash.usb.UsbDeviceInfo
import com.rootdeck.espdroid.espdroidflash.domain.BoardProfile
import com.rootdeck.espdroid.espdroidflash.domain.FlashCoordinatorUiState
import com.rootdeck.espdroid.espdroidflash.domain.FlashPlanEngine
import com.rootdeck.espdroid.espdroidflash.domain.PartitionCsvUiState
import com.rootdeck.espdroid.espdroidflash.domain.PlannedSegmentUi
import com.rootdeck.espdroid.espdroidflash.ui.components.BannerNotice
import com.rootdeck.espdroid.espdroidflash.ui.components.EraseAllConfirmDialog
import com.rootdeck.espdroid.espdroidflash.ui.components.PlannedSegmentsCard
import com.rootdeck.espdroid.espdroidflash.ui.components.PreflightPanel
import com.rootdeck.espdroid.espdroidflash.ui.components.UnverifiedWriteConfirmDialog
import com.rootdeck.espdroid.espdroidflash.ui.components.formatBytesCompact
import com.rootdeck.espdroid.espdroidflash.ui.theme.DarkDisabledText
import com.rootdeck.espdroid.espdroidflash.ui.theme.MonoStyle

@Composable
fun FlashConfigurationScreen(
    state: FlashCoordinatorUiState,
    onRefreshDevices: () -> Unit,
    onSelectDevice: (UsbDeviceInfo) -> Unit,
    onRequestPermission: (UsbDeviceInfo) -> Unit,
    onIdentifyChip: () -> Unit,
    onLoadDefaultPartitionCsv: (Boolean) -> Unit,
    onPickBinFiles: () -> Unit,
    onPickPartitionCsv: () -> Unit,
    onToggleRowEnabled: (String, Boolean) -> Unit,
    onUpdateStartHex: (String, String) -> Unit,
    onUpdateEndHex: (String, String) -> Unit,
    onNormalizeHexFields: (String) -> Unit,
    onSyncRowEndToSize: (String) -> Unit = {},
    onAssignPartition: (String, String?) -> Unit,
    onRemoveRow: (String) -> Unit,
    onUpdateBaudRates: (Int, Int, Boolean) -> Unit,
    onUpdateExplicitFlashMode: (FirmwareMetadata.FlashMode?) -> Unit,
    onUpdateExplicitFlashFreq: (FirmwareMetadata.FlashFreq?) -> Unit,
    onUpdateExplicitFlashSize: (FirmwareMetadata.FlashSize?) -> Unit,
    onUpdateVerificationMode: (FlashConfig.VerificationMode) -> Unit,
    onUpdateResetProfile: (FlashConfig.ResetProfile) -> Unit,
    onUpdateHeaderPatchMode: (FlashConfig.HeaderPatchMode) -> Unit,
    onUpdateStubPolicy: (Boolean, Boolean) -> Unit,
    onToggleIncludeCompiledPartitionTable: (Boolean) -> Unit,
    onUpdatePartitionTableOffsetHex: (String) -> Unit,
    onResetToDefaults: () -> Unit,
    onFlashNow: () -> Unit,
    onCancelSession: () -> Unit = {},
    onEraseAllNow: () -> Unit,
    onDismissBanner: () -> Unit,
    onPulseManualReset: (Boolean) -> Unit = {},
    onOpenFullLogs: (() -> Unit)? = null,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val selectedBoard = state.selectedBoardProfile
    var showEraseDialog by remember { mutableStateOf(false) }
    var showUnverifiedDialog by remember { mutableStateOf(false) }
    var showPreflightDetails by rememberSaveable { mutableStateOf(false) }
    var showFlashPlan by rememberSaveable { mutableStateOf(false) }
    var invalidFileDialogMessage by rememberSaveable { mutableStateOf<String?>(null) }
    LaunchedEffect(state.bannerMessage) {
        val message = state.bannerMessage
        if (!message.isNullOrBlank() && (message.contains("Rejected ") || message.contains("not a .bin", ignoreCase = true))) {
            invalidFileDialogMessage = message
        }
    }
    val compiledSegment = state.plannedSegments.firstOrNull { it.isAutoCompiledPartitionTable }

    Column(
        modifier = modifier
            .fillMaxSize()
            .imePadding(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .widthIn(max = 960.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            if (!state.bannerMessage.isNullOrBlank()) {
                BannerNotice(message = state.bannerMessage, onDismiss = onDismissBanner)
            }

            // 1. Selected board summary + upper-left Download partition CSV with inline status
            PartitionCsvHeaderBlock(
                selectedBoard = selectedBoard,
                partitionCsv = state.partitionCsv,
                compiledTableSegment = compiledSegment,
                recommendIncludePartitionTable = state.preflightReport.recommendIncludePartitionTable,
                onLoadDefaultPartitionCsv = onLoadDefaultPartitionCsv,
                onPickPartitionCsv = onPickPartitionCsv,
                onEnableCompiledPartitionTable = { onToggleIncludeCompiledPartitionTable(true) }
            )

            // 2. Firmware files + Start / End addresses + Add .BIN
            FirmwareEntriesEditor(
                rows = state.binRows,
                parsedPartitionTable = state.partitionCsv.parsedTable,
                onToggleRowEnabled = onToggleRowEnabled,
                onUpdateStartHex = onUpdateStartHex,
                onUpdateEndHex = onUpdateEndHex,
                onNormalizeHexFields = onNormalizeHexFields,
                onSyncRowEndToSize = onSyncRowEndToSize,
                onAssignPartition = onAssignPartition,
                onRemoveRow = onRemoveRow
            )

            OutlinedButton(
                onClick = onPickBinFiles,
                border = BorderStroke(1.dp, cs.outline),
                colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.primary),
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("add_bin_button")
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Add .BIN", fontWeight = FontWeight.SemiBold)
            }

            // 3. Collapsed-by-default Advanced flash settings
            AdvancedFlashSettingsAccordion(
                state = state,
                selectedBoard = selectedBoard,
                onUpdateExplicitFlashMode = onUpdateExplicitFlashMode,
                onUpdateExplicitFlashFreq = onUpdateExplicitFlashFreq,
                onUpdateExplicitFlashSize = onUpdateExplicitFlashSize,
                onUpdateVerificationMode = onUpdateVerificationMode,
                onUpdateHeaderPatchMode = onUpdateHeaderPatchMode,
                onUpdateBaudRates = onUpdateBaudRates,
                onUpdateResetProfile = onUpdateResetProfile,
                onUpdateStubPolicy = onUpdateStubPolicy,
                onToggleIncludeCompiledPartitionTable = onToggleIncludeCompiledPartitionTable,
                onUpdatePartitionTableOffsetHex = onUpdatePartitionTableOffsetHex,
                onResetToDefaults = onResetToDefaults,
                onRequestEraseAll = { showEraseDialog = true },
                onPulseManualReset = onPulseManualReset
            )

            // 4. Compact USB device section
            UsbDeviceSection(
                state = state,
                selectedBoard = selectedBoard,
                onRefreshDevices = onRefreshDevices,
                onSelectDevice = onSelectDevice,
                onRequestPermission = onRequestPermission,
                onIdentifyChip = onIdentifyChip
            )

            // 5. Compact Readiness summary (with collapsed View details)
            ReadinessSummaryCard(
                report = state.preflightReport,
                expanded = showPreflightDetails,
                onToggleExpanded = { showPreflightDetails = !showPreflightDetails }
            )

            // 6. Optional collapsed Review flash plan
            ReviewFlashPlanAccordion(
                segments = state.plannedSegments,
                expanded = showFlashPlan,
                onToggleExpanded = { showFlashPlan = !showFlashPlan }
            )

            // 7. Quiet collapsed Session logs (hidden when empty)
            if (state.logs.isNotEmpty()) {
                CollapsibleConfigLogsSection(
                    logs = state.logs,
                    onOpenFullLogs = onOpenFullLogs
                )
            }

            Spacer(Modifier.height(16.dp))
        }

        // Fixed bottom action bar: Flash (idle) or Stop (only when running)
        Surface(
            color = cs.background,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
            ) {
                HorizontalDivider(color = cs.outlineVariant)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    if (state.session.isRunning) {
                        OutlinedButton(
                            onClick = onCancelSession,
                            border = BorderStroke(1.dp, cs.error),
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = cs.error),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("config_stop_button")
                        ) {
                            Icon(Icons.Filled.Cancel, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text("Stop", fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        val conciseBlocker = conciseBlockingReason(state)
                        if (conciseBlocker != null) {
                            Text(
                                text = conciseBlocker,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("flash_blocking_reason")
                            )
                        }

                        Button(
                            onClick = {
                                if (state.preflightReport.requiresUnverifiedConfirmation) {
                                    showUnverifiedDialog = true
                                } else {
                                    onFlashNow()
                                }
                            },
                            enabled = state.preflightReport.canFlash,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = cs.primary,
                                contentColor = cs.onPrimary,
                                disabledContainerColor = cs.surfaceContainerLow,
                                disabledContentColor = DarkDisabledText
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(48.dp)
                                .testTag("start_flashing_button")
                        ) {
                            Icon(Icons.Filled.Bolt, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(
                                text = "Flash",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold
                            )
                        }
                    }
                }
            }
        }
    }

    invalidFileDialogMessage?.let { message ->
        AlertDialog(
            onDismissRequest = {
                invalidFileDialogMessage = null
                onDismissBanner()
            },
            title = { Text("Unsupported file") },
            text = { Text(message) },
            confirmButton = {
                TextButton(onClick = {
                    invalidFileDialogMessage = null
                    onDismissBanner()
                }) { Text("OK") }
            },
            modifier = Modifier.testTag("invalid_firmware_file_dialog")
        )
    }

    if (showEraseDialog && state.selectedDevice != null) {
        val detectedCap = state.detectedChipInfo?.takeIf { it.isFlashSizeReliable }?.detectedFlashSizeBytes
        val capacityLabel = state.settings.explicitFlashSize?.label
            ?: detectedCap?.let { formatBytesCompact(it) }
            ?: selectedBoard?.let { "${it.flashSizeMb} MB (profile)" }
            ?: "Unknown capacity"
        EraseAllConfirmDialog(
            targetLabel = state.selectedDevice.displayLabel,
            flashCapacityLabel = capacityLabel,
            onConfirm = {
                showEraseDialog = false
                onEraseAllNow()
            },
            onDismiss = { showEraseDialog = false }
        )
    }

    if (showUnverifiedDialog) {
        UnverifiedWriteConfirmDialog(
            onConfirm = {
                showUnverifiedDialog = false
                onFlashNow()
            },
            onDismiss = { showUnverifiedDialog = false }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PartitionCsvHeaderBlock(
    selectedBoard: BoardProfile?,
    partitionCsv: PartitionCsvUiState,
    compiledTableSegment: PlannedSegmentUi?,
    recommendIncludePartitionTable: Boolean,
    onLoadDefaultPartitionCsv: (Boolean) -> Unit,
    onPickPartitionCsv: () -> Unit,
    onEnableCompiledPartitionTable: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    var showPartitions by rememberSaveable { mutableStateOf(false) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("flash_addresses_heading_row"),
        verticalArrangement = Arrangement.spacedBy(8.dp),
        horizontalAlignment = Alignment.Start
    ) {
        Text(
            text = selectedBoard?.let { "${it.boardName} · ${it.chip} · ${it.flashSizeMb} MB" }
                ?: "No board selected",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Medium,
            color = cs.onSurfaceVariant
        )

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            val isError = !partitionCsv.errorMessage.isNullOrBlank() && partitionCsv.parsedTable == null
            OutlinedButton(
                onClick = { onLoadDefaultPartitionCsv(isError) },
                enabled = selectedBoard != null && !partitionCsv.isLoading && partitionCsv.parsedTable == null,
                border = BorderStroke(1.dp, if (isError) cs.error else cs.outline),
                colors = ButtonDefaults.outlinedButtonColors(
                    contentColor = if (isError) cs.error else cs.primary,
                    disabledContentColor = cs.tertiary
                ),
                modifier = Modifier
                    .align(Alignment.CenterVertically)
                    .minimumInteractiveComponentSize()
                    .testTag("load_default_csv_button")
            ) {
                when {
                    partitionCsv.isLoading -> {
                        CircularProgressIndicator(modifier = Modifier.size(15.dp), strokeWidth = 2.dp, color = cs.primary)
                        Spacer(Modifier.width(8.dp))
                        Text("Downloading default CSV…", maxLines = 1)
                    }
                    isError -> {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Retry download", maxLines = 1)
                    }
                    partitionCsv.parsedTable != null -> {
                        Icon(Icons.Filled.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(
                            if (partitionCsv.fileName == selectedBoard?.fileLink?.substringAfterLast('/')) {
                                "Default file downloaded"
                            } else {
                                "CSV loaded"
                            },
                            maxLines = 1
                        )
                    }
                    else -> {
                        Icon(Icons.Filled.Download, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Download default CSV", maxLines = 1)
                    }
                }
            }
            OutlinedButton(
                onClick = onPickPartitionCsv,
                enabled = selectedBoard != null && !partitionCsv.isLoading,
                modifier = Modifier
                    .align(Alignment.CenterVertically)
                    .minimumInteractiveComponentSize()
                    .testTag("pick_partition_csv_button")
            ) {
                Text("Load CSV", maxLines = 1)
            }
            if (partitionCsv.isLoading) {
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth(), color = cs.primary)
                    Text(
                        "Downloading and validating the board's default partition table…",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            }

            when {
                partitionCsv.parsedTable != null && partitionCsv.fileName != null -> {
                    Text(
                        text = "${partitionCsv.fileName} ready · ${partitionCsv.parsedTable.entries.size} partitions",
                        style = MonoStyle,
                        color = cs.tertiary,
                        modifier = Modifier
                            .align(Alignment.CenterVertically)
                            .testTag("csv_status_inline")
                    )
                }
                !partitionCsv.isLoading && partitionCsv.errorMessage == null -> {
                    Text(
                        text = "Not loaded",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant,
                        modifier = Modifier
                            .align(Alignment.CenterVertically)
                            .testTag("csv_status_inline")
                    )
                }
            }
        }

        if (!partitionCsv.errorMessage.isNullOrBlank()) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = partitionCsv.errorMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.error,
                    modifier = Modifier.weight(1f)
                )
                TextButton(
                    onClick = { onLoadDefaultPartitionCsv(true) },
                    modifier = Modifier.testTag("retry_csv_button")
                ) {
                    Text("Retry")
                }
            }
        }

        if (!partitionCsv.compiledPartitionError.isNullOrBlank()) {
            Text(
                text = partitionCsv.compiledPartitionError,
                style = MaterialTheme.typography.bodySmall,
                color = cs.error,
                modifier = Modifier.testTag("compiled_partition_error_text")
            )
        }

        if (recommendIncludePartitionTable) {
            Surface(
                color = cs.surfaceContainerLow,
                border = BorderStroke(1.dp, cs.outline),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("erased_partition_table_card")
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = null,
                        tint = cs.secondary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Erased partition table (0xFFFFFFFF) detected on target.",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurface,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            if (partitionCsv.parsedTable != null) {
                                onEnableCompiledPartitionTable()
                            } else {
                                onLoadDefaultPartitionCsv(false)
                            }
                        },
                        enabled = partitionCsv.parsedTable != null || (selectedBoard != null && !partitionCsv.isLoading),
                        border = BorderStroke(1.dp, cs.primary),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("include_partition_table_recommendation_button")
                    ) {
                        Text(
                            text = if (partitionCsv.parsedTable != null) "Include table" else "Load CSV",
                            style = MaterialTheme.typography.labelMedium,
                            color = cs.primary
                        )
                    }
                }
            }
        }

        if (compiledTableSegment != null) {
            Text(
                text = "Partition table · generated from CSV · ${FlashPlanEngine.formatHex(compiledTableSegment.offsetBytes)}",
                style = MonoStyle,
                color = cs.onSurfaceVariant,
                modifier = Modifier.testTag("compiled_partition_table_row")
            )
        }

        if (partitionCsv.parsedTable != null) {
            Row(
                modifier = Modifier
                    .clickable { showPartitions = !showPartitions }
                    .minimumInteractiveComponentSize()
                    .testTag("csv_partitions_toggle"),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = if (showPartitions) "Hide partitions" else "View partitions",
                    style = MaterialTheme.typography.labelMedium,
                    color = cs.primary
                )
                Icon(
                    imageVector = if (showPartitions) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = "Toggle CSV partitions",
                    tint = cs.primary,
                    modifier = Modifier.size(18.dp)
                )
            }

            AnimatedVisibility(visible = showPartitions) {
                Surface(
                    color = cs.surfaceContainerLow,
                    border = BorderStroke(1.dp, cs.outlineVariant),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        partitionCsv.parsedTable.entries.forEach { entry ->
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "${entry.name} (${entry.type}/${entry.subtype})",
                                    style = MonoStyle,
                                    color = cs.onSurface,
                                    modifier = Modifier.weight(1f)
                                )
                                Text(
                                    text = "${FlashPlanEngine.formatHex(entry.offset)}..${FlashPlanEngine.formatHex(entry.endOffsetExclusive)}",
                                    style = MonoStyle,
                                    color = cs.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ReadinessSummaryCard(
    report: com.rootdeck.espdroid.espdroidflash.domain.PreflightReport,
    expanded: Boolean,
    onToggleExpanded: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val blockCount = report.blockingReasons.size
    val warningCount = report.warnings.size

    Surface(
        color = cs.surfaceContainerLow,
        border = BorderStroke(1.dp, cs.outlineVariant),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpanded)
                    .minimumInteractiveComponentSize()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag("preflight_details_toggle"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = if (blockCount > 0 || warningCount > 0) Icons.Filled.Warning else Icons.Filled.CheckCircle,
                        contentDescription = null,
                        tint = when {
                            blockCount > 0 -> cs.error
                            warningCount > 0 -> cs.secondary
                            else -> cs.tertiary
                        },
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = when {
                            blockCount > 0 -> "$blockCount item(s) need attention"
                            warningCount > 0 -> "Ready to flash ($warningCount note)"
                            else -> "Ready to flash"
                        },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface
                    )
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = "View details",
                        style = MaterialTheme.typography.labelMedium,
                        color = cs.primary
                    )
                    Spacer(Modifier.width(2.dp))
                    Icon(
                        imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                        contentDescription = null,
                        tint = cs.primary,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
                        .testTag("preflight_details_content"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HorizontalDivider(color = cs.outlineVariant)
                    PreflightPanel(report = report)
                }
            }
        }
    }
}

@Composable
private fun ReviewFlashPlanAccordion(
    segments: List<PlannedSegmentUi>,
    expanded: Boolean,
    onToggleExpanded: () -> Unit
) {
    val cs = MaterialTheme.colorScheme

    Surface(
        color = cs.surfaceContainerLow,
        border = BorderStroke(1.dp, cs.outlineVariant),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(onClick = onToggleExpanded)
                    .minimumInteractiveComponentSize()
                    .padding(horizontal = 16.dp, vertical = 12.dp)
                    .testTag("review_flash_plan_toggle"),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ListAlt,
                        contentDescription = null,
                        tint = cs.primary,
                        modifier = Modifier.size(18.dp)
                    )
                    Text(
                        text = "Review flash plan (${segments.size})",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface
                    )
                }
                Icon(
                    imageVector = if (expanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                    contentDescription = if (expanded) "Collapse flash plan" else "Expand flash plan",
                    tint = cs.onSurfaceVariant
                )
            }

            AnimatedVisibility(visible = expanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 14.dp)
                        .testTag("review_flash_plan_content"),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    HorizontalDivider(color = cs.outlineVariant)
                    PlannedSegmentsCard(segments = segments)
                }
            }
        }
    }
}

private fun conciseBlockingReason(state: FlashCoordinatorUiState): String? {
    if (state.preflightReport.canFlash || state.preflightReport.blockingReasons.isEmpty()) return null
    val hasFirmwareIssue = state.binRows.none { it.enabled } ||
        state.binRows.any { it.enabled && it.rowValidationError != null }
    return when {
        state.selectedBoardProfile == null -> "Select a board profile first."
        hasFirmwareIssue -> "Resolve firmware file address or validation issue."
        state.selectedDevice == null -> "Connect a USB OTG device to flash."
        else -> state.preflightReport.blockingReasons.first()
    }
}
