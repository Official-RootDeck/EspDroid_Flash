package com.rootdeck.espdroid.espdroidflash.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.esp.flash.FlashState
import com.rootdeck.espdroid.espdroidflash.domain.ActiveOperationKind
import com.rootdeck.espdroid.espdroidflash.domain.FlashCoordinatorUiState
import com.rootdeck.espdroid.espdroidflash.ui.components.SectionHeader
import com.rootdeck.espdroid.espdroidflash.ui.components.StatusBadge
import com.rootdeck.espdroid.espdroidflash.ui.components.StatusTone
import com.rootdeck.espdroid.espdroidflash.ui.components.formatBytesCompact
import com.rootdeck.espdroid.espdroidflash.ui.theme.MonoStyle
import kotlinx.coroutines.delay
import java.util.Locale

@Composable
fun FlashingProgressScreen(
    state: FlashCoordinatorUiState,
    onCancelSession: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val session = state.session
    val progress = session.progress

    var logsExpanded by rememberSaveable { mutableStateOf(false) }
    var showStopConfirmDialog by remember { mutableStateOf(false) }
    var elapsedSeconds by remember(session.operation, session.isRunning) { mutableLongStateOf(0L) }

    LaunchedEffect(session.isRunning) {
        if (session.isRunning) {
            val startMs = System.currentTimeMillis()
            while (true) {
                elapsedSeconds = ((System.currentTimeMillis() - startMs) / 1000L).coerceAtLeast(0L)
                delay(500L)
            }
        }
    }

    val isDestructiveWritePhase = session.flashState == FlashState.FLASHING ||
        session.flashState == FlashState.FLASH_PREPARATION ||
        session.flashState == FlashState.VERIFYING ||
        session.operation == ActiveOperationKind.ERASING_ALL

    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .widthIn(max = 880.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            // 1. Live Progress Card
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow),
                border = BorderStroke(1.dp, cs.outlineVariant)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    SectionHeader(
                        title = when (session.operation) {
                            ActiveOperationKind.FLASHING -> "Firmware Flash Session"
                            ActiveOperationKind.VERIFYING -> "Verify Session"
                            ActiveOperationKind.ERASING_ALL -> "Full-Chip Erase Session"
                            ActiveOperationKind.ERASING_REGION -> "Region Erase Session"
                            ActiveOperationKind.IDENTIFYING -> "Chip Identification"
                            ActiveOperationKind.NONE -> "Flash Session"
                        },
                        subtitle = "${formatStateLabel(session.flashState)} · Elapsed ${elapsedSeconds}s",
                        icon = Icons.Filled.Build
                    )

                    if (progress != null && progress.totalBytes > 0L) {
                        val fraction = (progress.overallPercent / 100f).coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { fraction },
                            color = cs.primary,
                            trackColor = cs.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .testTag("flash_progress_bar_determinate")
                        )
                        val kbps = if (elapsedSeconds > 0L && progress.totalBytesProcessed > 0L) {
                            String.format(Locale.US, "%.1f KB/s", (progress.totalBytesProcessed / 1024.0) / elapsedSeconds)
                        } else {
                            "-- KB/s"
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(
                                text = "${progress.overallPercent}% · ${formatBytesCompact(progress.totalBytesProcessed)} / ${formatBytesCompact(progress.totalBytes)}",
                                style = MonoStyle,
                                color = cs.onSurface
                            )
                            Text(
                                text = "${progress.currentBaudRate} bps · $kbps",
                                style = MonoStyle,
                                color = cs.primary
                            )
                        }
                        if (progress.totalSegments > 0) {
                            Text(
                                text = "Segment ${progress.currentSegmentIndex + 1}/${progress.totalSegments}: ${progress.segmentName} @ 0x${
                                    progress.segmentOffset.toString(16).uppercase(Locale.US)
                                } (${progress.segmentPercent}%)",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                        if (progress.message.isNotBlank()) {
                            Text(
                                text = progress.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.onSurfaceVariant
                            )
                        }
                    } else {
                        LinearProgressIndicator(
                            color = cs.primary,
                            trackColor = cs.surfaceContainerHigh,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(8.dp)
                                .testTag("flash_progress_bar_indeterminate")
                        )
                        Text(
                            text = progress?.message?.takeIf { it.isNotBlank() }
                                ?: "Communicating with ESP bootloader…",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }

                    HorizontalDivider(color = cs.outlineVariant)
                    Text(
                        text = "Board profile: ${state.selectedBoardProfile?.let { "${it.boardName} (${it.chip}, ${it.flashSizeMb} MB)" } ?: "None"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                    Text(
                        text = "Detected chip: ${state.detectedChipInfo?.let { "${it.chipName} (${it.architecture})" } ?: "Pending probe"}",
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.onSurfaceVariant
                    )
                }
            }

            // 2. Execution Pipeline Steps
            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow),
                border = BorderStroke(1.dp, cs.outlineVariant)
            ) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text(
                        text = "Execution Pipeline",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = cs.onSurface
                    )
                    val steps = listOf(
                        FlashState.USB_PERMISSION to "USB Permission",
                        FlashState.SYNCING to "Bootloader Sync",
                        FlashState.CHIP_DETECTION to "Chip Detection",
                        FlashState.STUB_LOADING to "Uploading RAM Stub",
                        FlashState.FLASH_PREPARATION to "Erasing / Preparing Region",
                        FlashState.FLASHING to "Writing Flash",
                        FlashState.VERIFYING to "Verifying Checksum",
                        FlashState.COMPLETED to "Finalizing & Reset"
                    )
                    steps.forEachIndexed { idx, (stepState, label) ->
                        if (idx > 0) {
                            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.6f))
                        }
                        PipelineStepRow(
                            stepLabel = label,
                            stepState = stepState,
                            currentState = session.flashState
                        )
                    }
                }
            }

            // 3. Flash Logs Accordion (Collapsed by Default)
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
                            .clickable { logsExpanded = !logsExpanded }
                            .minimumInteractiveComponentSize()
                            .padding(horizontal = 14.dp, vertical = 12.dp)
                            .testTag("flash_logs_accordion_toggle"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(Icons.Filled.Terminal, contentDescription = null, tint = cs.primary, modifier = Modifier.size(18.dp))
                            Text(
                                text = "Flash Logs (${state.logs.size})",
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = cs.onSurface
                            )
                        }
                        Icon(
                            imageVector = if (logsExpanded) Icons.Filled.ExpandLess else Icons.Filled.ExpandMore,
                            contentDescription = if (logsExpanded) "Collapse flash logs" else "Expand flash logs",
                            tint = cs.onSurfaceVariant
                        )
                    }

                    AnimatedVisibility(visible = logsExpanded) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 8.dp)
                                .testTag("flash_logs_accordion_content"),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            HorizontalDivider(color = cs.outlineVariant)
                            val recentLogs = state.logs.takeLast(50).asReversed()
                            if (recentLogs.isEmpty()) {
                                Text(
                                    text = "Waiting for log entries…",
                                    style = MonoStyle,
                                    color = cs.onSurfaceVariant
                                )
                            } else {
                                recentLogs.forEach { entry ->
                                    Text(
                                        text = "[${entry.level.name}] [${entry.category}] ${entry.message}",
                                        style = MonoStyle,
                                        color = when (entry.level) {
                                            com.esp.flash.util.FlashLogger.Level.ERROR -> cs.error
                                            com.esp.flash.util.FlashLogger.Level.WARN -> cs.secondary
                                            else -> cs.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bottom Cancel bar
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
                        .padding(horizontal = 16.dp, vertical = 12.dp)
                ) {
                    OutlinedButton(
                        onClick = {
                            if (isDestructiveWritePhase) {
                                showStopConfirmDialog = true
                            } else {
                                onCancelSession()
                            }
                        },
                        enabled = session.isRunning && session.flashState != FlashState.CANCELLING,
                        border = BorderStroke(
                            1.dp,
                            if (session.isRunning && session.flashState != FlashState.CANCELLING) {
                                cs.error
                            } else {
                                cs.outlineVariant
                            }
                        ),
                        colors = ButtonDefaults.outlinedButtonColors(
                            contentColor = cs.error,
                            disabledContentColor = cs.onSurfaceVariant.copy(alpha = 0.5f)
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("cancel_flash_button")
                    ) {
                        Icon(Icons.Filled.Cancel, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            text = if (session.flashState == FlashState.CANCELLING) "Stopping…" else "Stop",
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }
            }
        }
    }

    if (showStopConfirmDialog) {
        AlertDialog(
            onDismissRequest = { showStopConfirmDialog = false },
            containerColor = cs.surfaceContainerLow,
            icon = { Icon(Icons.Filled.Cancel, contentDescription = null, tint = cs.error) },
            title = { Text("Stop Active Flash?", color = cs.onSurface) },
            text = {
                Text(
                    "SPI flash sectors are currently being modified. Stopping now can leave device firmware partially programmed or non-bootable.",
                    color = cs.onSurfaceVariant
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        showStopConfirmDialog = false
                        onCancelSession()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = cs.error, contentColor = cs.onError),
                    modifier = Modifier.testTag("confirm_stop_flash_button")
                ) {
                    Text("Stop")
                }
            },
            dismissButton = {
                OutlinedButton(
                    onClick = { showStopConfirmDialog = false },
                    modifier = Modifier.testTag("continue_flashing_dialog_button")
                ) {
                    Text("Continue Flashing")
                }
            }
        )
    }
}

private fun formatStateLabel(state: FlashState): String = when (state) {
    FlashState.IDLE -> "Idle"
    FlashState.USB_PERMISSION -> "Requesting USB Permission"
    FlashState.SYNCING -> "Syncing Bootloader"
    FlashState.CHIP_DETECTION -> "Identifying Chip"
    FlashState.STUB_LOADING -> "Uploading Stub"
    FlashState.FLASH_PREPARATION -> "Preparing / Erasing Region"
    FlashState.FLASHING -> "Writing Flash"
    FlashState.VERIFYING -> "Verifying Checksum"
    FlashState.COMPLETED -> "Completed"
    FlashState.CANCELLING -> "Cancelling"
    FlashState.CANCELLED -> "Cancelled"
    FlashState.DISCONNECTED -> "USB Disconnected"
    FlashState.RECOVERY_REQUIRED -> "Recovery Required"
    FlashState.FAILED -> "Failed"
}

private fun stepRank(state: FlashState): Int = when (state) {
    FlashState.USB_PERMISSION -> 0
    FlashState.SYNCING -> 1
    FlashState.CHIP_DETECTION -> 2
    FlashState.STUB_LOADING -> 3
    FlashState.FLASH_PREPARATION -> 4
    FlashState.FLASHING -> 5
    FlashState.VERIFYING -> 6
    FlashState.COMPLETED -> 7
    else -> -1
}

@Composable
private fun PipelineStepRow(
    stepLabel: String,
    stepState: FlashState,
    currentState: FlashState
) {
    val cs = MaterialTheme.colorScheme
    val stepIndex = stepRank(stepState)
    val currentIndex = stepRank(currentState)

    val isFailedTerminal = currentState == FlashState.FAILED ||
        currentState == FlashState.RECOVERY_REQUIRED ||
        currentState == FlashState.DISCONNECTED ||
        currentState == FlashState.CANCELLED

    val (pillLabel, tone, isProcessing) = when {
        currentState == FlashState.COMPLETED -> Triple("Completed", StatusTone.SUCCESS, false)
        isFailedTerminal && currentIndex == stepIndex -> Triple("Failed", StatusTone.ERROR, false)
        currentIndex > stepIndex -> Triple("Completed", StatusTone.SUCCESS, false)
        currentIndex == stepIndex -> Triple("Processing", StatusTone.INFO, true)
        else -> Triple("Waiting", StatusTone.NEUTRAL, false)
    }

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            if (isProcessing) {
                CircularProgressIndicator(
                    modifier = Modifier.size(16.dp),
                    strokeWidth = 2.dp,
                    color = cs.primary
                )
            } else {
                val icon = when (tone) {
                    StatusTone.SUCCESS -> Icons.Filled.CheckCircle
                    StatusTone.ERROR -> Icons.Filled.Error
                    else -> Icons.Filled.Schedule
                }
                val tint = when (tone) {
                    StatusTone.SUCCESS -> cs.tertiary
                    StatusTone.ERROR -> cs.error
                    else -> cs.onSurfaceVariant
                }
                Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(18.dp))
            }
            Text(
                text = stepLabel,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = if (isProcessing) FontWeight.SemiBold else FontWeight.Normal,
                color = cs.onSurface
            )
        }
        StatusBadge(
            label = pillLabel,
            icon = when (tone) {
                StatusTone.SUCCESS -> Icons.Filled.CheckCircle
                StatusTone.ERROR -> Icons.Filled.Error
                else -> Icons.Filled.Schedule
            },
            tone = tone
        )
    }
}
