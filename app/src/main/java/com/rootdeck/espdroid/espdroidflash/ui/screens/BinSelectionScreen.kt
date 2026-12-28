package com.rootdeck.espdroid.espdroidflash.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.rootdeck.espdroid.espdroidflash.domain.BinEntryRow
import com.rootdeck.espdroid.espdroidflash.domain.FlashCoordinatorUiState
import com.rootdeck.espdroid.espdroidflash.ui.components.BannerNotice
import com.rootdeck.espdroid.espdroidflash.ui.components.formatBytesCompact
import com.rootdeck.espdroid.espdroidflash.ui.theme.DarkDisabledText
import com.rootdeck.espdroid.espdroidflash.ui.theme.MonoStyle

@Composable
fun BinSelectionScreen(
    state: FlashCoordinatorUiState,
    onPickBinFiles: () -> Unit,
    onRemoveRow: (String) -> Unit,
    onNext: () -> Unit,
    onDismissBanner: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val selectedBoard = state.selectedBoardProfile
    val validBins = state.binRows.filter { it.enabled && it.file.inspectionError == null }
    val hasValidBins = validBins.isNotEmpty()

    Column(
        modifier = modifier.fillMaxSize(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .widthIn(max = 900.dp)
                .padding(horizontal = 16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Spacer(Modifier.size(4.dp))

            if (!state.bannerMessage.isNullOrBlank()) {
                BannerNotice(message = state.bannerMessage, onDismiss = onDismissBanner)
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Select firmware files",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onBackground
                )
                Text(
                    text = selectedBoard?.let { "${it.boardName} · ${it.chip} · ${it.flashSizeMb} MB" }
                        ?: "Only .bin firmware images are accepted.",
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.onSurfaceVariant
                )
            }

            OutlinedButton(
                onClick = onPickBinFiles,
                border = BorderStroke(1.dp, cs.outline),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = cs.surfaceContainerLow,
                    contentColor = cs.primary
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .testTag("pick_bin_files_button")
            ) {
                Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text("Add .BIN", fontWeight = FontWeight.SemiBold)
            }

            if (state.binRows.isEmpty()) {
                Surface(
                    color = cs.surfaceContainerLow,
                    border = BorderStroke(1.dp, cs.outlineVariant),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Description,
                            contentDescription = null,
                            tint = cs.onSurfaceVariant,
                            modifier = Modifier.size(28.dp)
                        )
                        Text(
                            text = "No .bin files added",
                            style = MaterialTheme.typography.titleSmall,
                            color = cs.onSurface
                        )
                        Text(
                            text = "Only .bin files are accepted. Tap Add .BIN above to pick your firmware binaries.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
            } else {
                Text(
                    text = "Firmware files (${state.binRows.size})",
                    style = MaterialTheme.typography.titleMedium,
                    color = cs.onSurface
                )
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .testTag("selected_bin_list"),
                    contentPadding = PaddingValues(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    items(state.binRows, key = { it.id }) { row ->
                        SelectedBinItemCard(
                            row = row,
                            index = state.binRows.indexOf(row),
                            onRemove = { onRemoveRow(row.id) }
                        )
                    }
                }
            }
        }

        // Fixed bottom bar: summary on left, Continue aligned bottom-right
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
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    val totalSize = validBins.sumOf { it.file.byteSize.coerceAtLeast(0L) }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (hasValidBins) "${validBins.size} .bin file(s)" else "Add at least 1 .bin",
                            style = MaterialTheme.typography.titleSmall,
                            color = cs.onSurface
                        )
                        if (totalSize > 0L) {
                            Text(
                                text = "Total: ${formatBytesCompact(totalSize)}",
                                style = MonoStyle,
                                color = cs.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                    Button(
                        onClick = onNext,
                        enabled = hasValidBins,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cs.primary,
                            contentColor = cs.onPrimary,
                            disabledContainerColor = cs.surfaceContainerLow,
                            disabledContentColor = DarkDisabledText
                        ),
                        modifier = Modifier
                            .height(48.dp)
                            .widthIn(min = 124.dp)
                            .testTag("next_to_config_button")
                    ) {
                        Text("Continue", fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.width(6.dp))
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowForward,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectedBinItemCard(
    row: BinEntryRow,
    index: Int,
    onRemove: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val hasError = row.file.inspectionError != null
    Surface(
        color = cs.surfaceContainerLow,
        border = BorderStroke(1.dp, if (hasError) cs.error else cs.outlineVariant),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("selected_bin_card_$index")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Icon(
                imageVector = if (hasError) Icons.Filled.ErrorOutline else Icons.Filled.CheckCircle,
                contentDescription = if (hasError) "Invalid binary" else "Valid binary",
                tint = if (hasError) cs.error else cs.tertiary,
                modifier = Modifier.size(20.dp)
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = row.file.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = cs.onSurface
                )
                if (hasError) {
                    Text(
                        text = row.file.inspectionError.orEmpty().ifBlank { "Invalid .bin file" },
                        style = MaterialTheme.typography.bodySmall,
                        color = cs.error
                    )
                } else {
                    val chipText = row.file.suggestedChipName?.let { " · $it" } ?: ""
                    Text(
                        text = "${formatBytesCompact(row.file.byteSize)}$chipText",
                        style = MonoStyle,
                        color = cs.onSurfaceVariant
                    )
                }
            }
            IconButton(
                onClick = onRemove,
                modifier = Modifier
                    .minimumInteractiveComponentSize()
                    .testTag("bin_select_remove_$index")
            ) {
                Icon(
                    imageVector = Icons.Filled.Delete,
                    contentDescription = "Remove ${row.file.displayName}",
                    tint = cs.onSurfaceVariant
                )
            }
        }
    }
}
