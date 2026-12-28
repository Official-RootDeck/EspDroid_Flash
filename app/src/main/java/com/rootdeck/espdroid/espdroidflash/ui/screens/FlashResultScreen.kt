package com.rootdeck.espdroid.espdroidflash.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddCircleOutline
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.esp.flash.FlashErrorCode
import com.esp.flash.FlashResult
import com.esp.flash.VerificationOutcome
import com.rootdeck.espdroid.espdroidflash.domain.ActiveOperationKind
import com.rootdeck.espdroid.espdroidflash.domain.FlashCoordinatorUiState
import com.rootdeck.espdroid.espdroidflash.ui.components.StatusBadge
import com.rootdeck.espdroid.espdroidflash.ui.components.StatusTone
import com.rootdeck.espdroid.espdroidflash.ui.components.formatBytesCompact
import com.rootdeck.espdroid.espdroidflash.ui.theme.MonoStyle
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FlashResultScreen(
    state: FlashCoordinatorUiState,
    onRetryFlash: () -> Unit,
    onFlashAnother: () -> Unit = {},
    onBackToConfiguration: () -> Unit,
    onOpenLogs: () -> Unit,
    onCopyLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val session = state.session
    val result = session.result
    val error = session.error

    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .navigationBarsPadding()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .widthIn(max = 880.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            if (result != null) {
                val outcome = result.verificationOutcome
                val tone = when (outcome) {
                    VerificationOutcome.VERIFIED -> StatusTone.SUCCESS
                    VerificationOutcome.NOT_VERIFIED,
                    VerificationOutcome.VERIFICATION_UNSUPPORTED -> StatusTone.WARNING
                    VerificationOutcome.FAILED -> StatusTone.ERROR
                }
                val headline = when {
                    result.status == FlashResult.Status.CANCELLED -> "Flash Cancelled"
                    result.status == FlashResult.Status.FLASH_FAILED || outcome == VerificationOutcome.FAILED -> "Flash Failed"
                    outcome == VerificationOutcome.VERIFICATION_UNSUPPORTED -> "Flash Completed (Verification Unsupported)"
                    outcome == VerificationOutcome.NOT_VERIFIED -> "Flash Completed (Not Verified)"
                    result.status == FlashResult.Status.VERIFICATION_COMPLETE -> "Verification Completed"
                    else -> "Flash Completed & Verified"
                }
                val accentColor = when (tone) {
                    StatusTone.SUCCESS -> cs.tertiary
                    StatusTone.WARNING -> cs.secondary
                    StatusTone.ERROR -> cs.error
                    StatusTone.INFO, StatusTone.NEUTRAL -> cs.primary
                }
                val outcomeIcon = when (tone) {
                    StatusTone.SUCCESS -> Icons.Filled.CheckCircle
                    StatusTone.WARNING -> Icons.Filled.Warning
                    StatusTone.ERROR -> Icons.Filled.Error
                    StatusTone.INFO, StatusTone.NEUTRAL -> Icons.Filled.CheckCircle
                }
                val detectedChipLabel = result.chipInfo?.let { "${it.chipName} (${it.architecture})" }
                    ?: state.detectedChipInfo?.let { "${it.chipName} (${it.architecture})" }
                    ?: state.selectedBoardProfile?.chip
                    ?: "Unknown"

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("result_summary_card"),
                    colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow),
                    border = BorderStroke(1.dp, accentColor.copy(alpha = 0.65f))
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                imageVector = outcomeIcon,
                                contentDescription = null,
                                tint = accentColor,
                                modifier = Modifier.size(30.dp)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = headline,
                                    style = MaterialTheme.typography.titleLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = cs.onSurface
                                )
                                Text(
                                    text = "Chip: $detectedChipLabel · Protocol: ${result.executionMode}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                                Text(
                                    text = "Verify: ${result.verificationMethodUsed} · ${result.effectiveBaudRate} bps · ${result.durationMs} ms",
                                    style = MonoStyle,
                                    color = cs.onSurfaceVariant
                                )
                            }
                            StatusBadge(
                                label = outcome.name,
                                icon = outcomeIcon,
                                tone = tone
                            )
                        }

                        if (outcome == VerificationOutcome.NOT_VERIFIED) {
                            Text(
                                text = result.verificationNotice
                                    ?: "Verification was set to NONE. Sector checksum integrity was not checked after writing.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.secondary
                            )
                        } else if (outcome == VerificationOutcome.VERIFICATION_UNSUPPORTED) {
                            Text(
                                text = result.verificationNotice
                                    ?: "Selected chip or ROM bootloader does not support flash MD5 verification. Data integrity was not verified.",
                                style = MaterialTheme.typography.bodySmall,
                                color = cs.secondary
                            )
                        }

                        if (result.headerPatchNotes.isNotEmpty()) {
                            HorizontalDivider(color = cs.outlineVariant)
                            result.headerPatchNotes.forEach { note ->
                                Text(
                                    text = "• $note",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = cs.onSurfaceVariant
                                )
                            }
                        }

                        if (result.segmentSummaries.isNotEmpty()) {
                            HorizontalDivider(color = cs.outlineVariant)
                            Text(
                                text = "Programmed Segments",
                                style = MaterialTheme.typography.labelLarge,
                                color = cs.onSurface
                            )
                            result.segmentSummaries.forEach { seg ->
                                val startHex = "0x${seg.flashOffset.toString(16).uppercase(Locale.US)}"
                                val endExclHex = "0x${(seg.flashOffset + seg.sizeBytes).toString(16).uppercase(Locale.US)}"
                                val segStatusText = when {
                                    seg.isVerified -> if (result.verificationMethodUsed == "READBACK") "Readback Verified" else "MD5 Verified"
                                    outcome == VerificationOutcome.VERIFICATION_UNSUPPORTED -> "Verification Unsupported"
                                    outcome == VerificationOutcome.NOT_VERIFIED -> "Not Verified"
                                    else -> "Failed / Incomplete"
                                }
                                val segStatusColor = when {
                                    seg.isVerified -> cs.tertiary
                                    outcome == VerificationOutcome.VERIFICATION_UNSUPPORTED ||
                                        outcome == VerificationOutcome.NOT_VERIFIED -> cs.secondary
                                    else -> cs.error
                                }

                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = seg.name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Medium,
                                            color = cs.onSurface
                                        )
                                        Text(
                                            text = "$startHex..$endExclHex (excl.) · ${formatBytesCompact(seg.sizeBytes)}",
                                            style = MonoStyle,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        text = segStatusText,
                                        style = MonoStyle,
                                        color = segStatusColor
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (!session.eraseMessage.isNullOrBlank()) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("result_erase_card"),
                    colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow),
                    border = BorderStroke(1.dp, cs.tertiary.copy(alpha = 0.65f))
                ) {
                    Row(
                        modifier = Modifier.padding(18.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Filled.CheckCircle, contentDescription = null, tint = cs.tertiary, modifier = Modifier.size(28.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text(
                                text = "Erase Command Completed",
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = cs.onSurface
                            )
                            Text(
                                text = session.eraseMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurfaceVariant
                            )
                        }
                    }
                }
            }

            if (error != null) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("result_error_card"),
                    colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow),
                    border = BorderStroke(1.dp, cs.error.copy(alpha = 0.65f))
                ) {
                    Column(
                        modifier = Modifier.padding(18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = error.description,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = cs.onSurface,
                                modifier = Modifier.weight(1f)
                            )
                            StatusBadge(
                                label = error.errorCode.name,
                                icon = Icons.Filled.Error,
                                tone = StatusTone.ERROR
                            )
                        }
                        if (!error.technicalDetails.isNullOrBlank()) {
                            Text(
                                text = error.technicalDetails ?: "",
                                style = MonoStyle,
                                color = cs.onSurfaceVariant
                            )
                        }
                        if (!error.recommendedAction.isNullOrBlank()) {
                            Text(
                                text = "Recommended Action: ${error.recommendedAction}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = cs.onSurface
                            )
                        }
                        error.recoveryAdvice?.let { advice ->
                            Surface(
                                color = cs.surfaceContainerHigh,
                                border = BorderStroke(1.dp, cs.outlineVariant),
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(
                                    modifier = Modifier.padding(12.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Text(
                                        text = "Hardware Recovery Steps",
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = cs.onSurface
                                    )
                                    if (advice.summary.isNotBlank()) {
                                        Text(
                                            text = advice.summary,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurfaceVariant
                                        )
                                    }
                                    advice.steps.forEachIndexed { i, step ->
                                        Text(
                                            text = "${i + 1}. ${step.defaultInstruction}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = cs.onSurface
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (error != null && isRetryableResultError(error.errorCode) &&
                    state.preflightReport.canFlash && session.operation == ActiveOperationKind.FLASHING
                ) {
                    Button(
                        onClick = onRetryFlash,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cs.primary,
                            contentColor = cs.onPrimary
                        ),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("retry_flash_button")
                    ) {
                        Icon(Icons.Filled.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Retry")
                    }
                }

                if (error == null) {
                    Button(
                        onClick = onFlashAnother,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cs.primary,
                            contentColor = cs.onPrimary
                        ),
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("flash_another_button")
                    ) {
                        Icon(Icons.Filled.AddCircleOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Flash another")
                    }
                } else {
                    OutlinedButton(
                        onClick = onFlashAnother,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("flash_another_button")
                    ) {
                        Icon(Icons.Filled.AddCircleOutline, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Flash another")
                    }
                }

                OutlinedButton(
                    onClick = onBackToConfiguration,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("back_to_config_button")
                ) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Done")
                }

                OutlinedButton(
                    onClick = onOpenLogs,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("view_logs_result_button")
                ) {
                    Icon(Icons.Filled.Terminal, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("View Logs")
                }

                OutlinedButton(
                    onClick = onCopyLogs,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("copy_logs_result_button")
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Copy Redacted Logs")
                }
            }

            Text(
                text = "Esp_Droid_Flash",
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant
            )
        }
    }
}

private fun isRetryableResultError(code: FlashErrorCode): Boolean = when (code) {
    FlashErrorCode.BOOTLOADER_SYNC_FAILED,
    FlashErrorCode.TRANSFER_TIMEOUT,
    FlashErrorCode.PACKET_CORRUPTION,
    FlashErrorCode.USB_PERMISSION_DENIED,
    FlashErrorCode.USB_CONNECTION_FAILED,
    FlashErrorCode.STUB_UPLOAD_FAILED,
    FlashErrorCode.FLASH_ID_FAILED,
    FlashErrorCode.FLASH_VERIFY_FAILED,
    FlashErrorCode.FLASH_WRITE_FAILED,
    FlashErrorCode.CANCELLED -> true
    else -> false
}
