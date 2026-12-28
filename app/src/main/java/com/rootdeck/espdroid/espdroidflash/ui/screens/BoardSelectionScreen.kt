package com.rootdeck.espdroid.espdroidflash.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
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
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.esp.flash.chips.ChipRegistry
import com.rootdeck.espdroid.espdroidflash.data.PartitionCsvRemoteRepository
import com.rootdeck.espdroid.espdroidflash.domain.BoardProfile
import com.rootdeck.espdroid.espdroidflash.domain.FlashCoordinatorUiState
import com.rootdeck.espdroid.espdroidflash.domain.PartitionCsvUiState
import com.rootdeck.espdroid.espdroidflash.ui.components.BannerNotice
import com.rootdeck.espdroid.espdroidflash.ui.theme.DarkDisabledText
import com.rootdeck.espdroid.espdroidflash.ui.theme.MonoStyle

@Composable
fun BoardSelectionScreen(
    state: FlashCoordinatorUiState,
    onSearchQueryChange: (String) -> Unit,
    onSelectBoard: (BoardProfile) -> Unit,
    onContinue: () -> Unit,
    onRefreshCatalog: () -> Unit,
    onRetryCsv: () -> Unit = {},
    onDismissBanner: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    var collapsedGroups by rememberSaveable { mutableStateOf(setOf<String>()) }

    val query = state.boardSearchQuery.trim()
    val filteredProfiles = remember(state.catalog.profiles, query) {
        if (query.isEmpty()) {
            state.catalog.profiles
        } else {
            state.catalog.profiles.filter { profile ->
                val canonicalChip = ChipRegistry.normalizeName(profile.chip)
                profile.boardName.contains(query, ignoreCase = true) ||
                    profile.chip.contains(query, ignoreCase = true) ||
                    canonicalChip.contains(query, ignoreCase = true)
            }
        }
    }

    val groupedByChip = remember(filteredProfiles) {
        val map = linkedMapOf<String, MutableList<BoardProfile>>()
        for (p in filteredProfiles) {
            val canonicalChip = ChipRegistry.normalizeName(p.chip).ifBlank { p.chip }
            map.getOrPut(canonicalChip) { mutableListOf() }.add(p)
        }
        map.entries.map { it.key to it.value.toList() }
    }

    val selected = state.selectedBoardProfile
    val csv = state.partitionCsv
    val canContinue = selected != null &&
        csv.forBoardId == selected.id &&
        !csv.isLoading &&
        (csv.parsedTable != null || csv.errorMessage != null)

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
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (!state.bannerMessage.isNullOrBlank()) {
                Spacer(Modifier.size(4.dp))
                BannerNotice(message = state.bannerMessage, onDismiss = onDismissBanner)
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "${state.catalog.profiles.size} boards",
                    style = MonoStyle,
                    color = cs.onSurfaceVariant
                )
                TextButton(
                    onClick = onRefreshCatalog,
                    enabled = !state.catalog.isLoading,
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("refresh_catalog_button")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(if (state.catalog.isLoading) "Updating…" else "Refresh")
                }
            }

            OutlinedTextField(
                value = state.boardSearchQuery,
                onValueChange = onSearchQueryChange,
                label = { Text("Search boards or chip family") },
                placeholder = { Text("ESP32-S3, ESP32-C6, ESP8684…") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                trailingIcon = {
                    if (state.boardSearchQuery.isNotEmpty()) {
                        IconButton(
                            onClick = { onSearchQueryChange("") },
                            modifier = Modifier.minimumInteractiveComponentSize()
                        ) {
                            Icon(Icons.Filled.Clear, contentDescription = "Clear board search")
                        }
                    }
                },
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = cs.surfaceContainerHigh,
                    unfocusedContainerColor = cs.surfaceContainerHigh,
                    focusedBorderColor = cs.outline,
                    unfocusedBorderColor = cs.outlineVariant
                ),
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("board_search_input")
            )

            if (groupedByChip.isEmpty()) {
                Surface(
                    color = cs.surfaceContainerLow,
                    border = BorderStroke(1.dp, cs.outlineVariant),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 16.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Memory,
                            contentDescription = null,
                            tint = cs.onSurfaceVariant,
                            modifier = Modifier.size(28.dp)
                        )
                        Text(
                            text = "No matching boards for \"$query\".",
                            style = MaterialTheme.typography.titleSmall,
                            color = cs.onSurface
                        )
                        Text(
                            text = "Clear the search filter or tap Refresh.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f)
                        .testTag("board_catalog_list"),
                    contentPadding = PaddingValues(bottom = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    groupedByChip.forEach { (chipLabel, boards) ->
                        val isCollapsed = query.isEmpty() && collapsedGroups.contains(chipLabel)
                        item(key = "hdr_$chipLabel") {
                            ChipGroupHeaderRow(
                                chipLabel = chipLabel,
                                boardCount = boards.size,
                                isCollapsed = isCollapsed,
                                onToggleCollapse = {
                                    collapsedGroups = if (collapsedGroups.contains(chipLabel)) {
                                        collapsedGroups - chipLabel
                                    } else {
                                        collapsedGroups + chipLabel
                                    }
                                }
                            )
                        }
                        if (!isCollapsed) {
                            items(boards, key = { it.id }) { profile ->
                                BoardProfileRow(
                                    profile = profile,
                                    isSelected = profile.id == selected?.id,
                                    onSelect = { onSelectBoard(profile) }
                                )
                            }
                        }
                    }
                }
            }
        }

        // Fixed bottom bar: selection summary + inline CSV status on left, Continue aligned bottom-right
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
                if (selected != null && csv.forBoardId == selected.id && csv.isLoading) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        LinearProgressIndicator(Modifier.fillMaxWidth(), color = cs.primary)
                        Text(
                            "Downloading and checking the default partition CSV…",
                            style = MaterialTheme.typography.labelSmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    SelectedBoardSummaryText(
                        selected = selected,
                        csv = csv,
                        onRetryCsv = onRetryCsv,
                        modifier = Modifier.weight(1f)
                    )
                    Button(
                        onClick = onContinue,
                        enabled = canContinue,
                        colors = ButtonDefaults.buttonColors(
                            containerColor = cs.primary,
                            contentColor = cs.onPrimary,
                            disabledContainerColor = cs.surfaceContainerLow,
                            disabledContentColor = DarkDisabledText
                        ),
                        modifier = Modifier
                            .height(48.dp)
                            .widthIn(min = 124.dp)
                            .testTag("continue_board_button")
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
private fun SelectedBoardSummaryText(
    selected: BoardProfile?,
    csv: PartitionCsvUiState,
    onRetryCsv: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        if (selected != null) {
            Text(
                text = selected.boardName,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                color = cs.onSurface
            )
            Text(
                text = "${selected.chip} · ${selected.flashSizeMb} MB",
                style = MonoStyle,
                color = cs.tertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            InlineCsvStatusRow(
                selected = selected,
                csv = csv,
                onRetryCsv = onRetryCsv
            )
        } else {
            Text(
                text = "Select 1 board",
                style = MaterialTheme.typography.bodyMedium,
                color = cs.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun InlineCsvStatusRow(
    selected: BoardProfile,
    csv: PartitionCsvUiState,
    onRetryCsv: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val matchesBoard = csv.forBoardId == selected.id
    val expectedName = PartitionCsvRemoteRepository.deriveCsvFileName(selected.fileLink)

    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        modifier = Modifier.testTag("board_csv_status_row")
    ) {
        when {
            matchesBoard && csv.isLoading -> {
                CircularProgressIndicator(
                    modifier = Modifier.size(12.dp),
                    strokeWidth = 2.dp,
                    color = cs.primary
                )
                Text(
                    text = "Downloading $expectedName…",
                    style = MonoStyle,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            matchesBoard && csv.parsedTable != null -> {
                val fileName = csv.fileName ?: expectedName
                val count = csv.parsedTable.entries.size
                val statusText = when {
                    csv.isBundledFallback -> "Offline fallback · $fileName ($count)"
                    csv.isCached -> "Cached CSV · $fileName ($count)"
                    else -> "$fileName · $count partitions"
                }
                Text(
                    text = statusText,
                    style = MonoStyle,
                    color = cs.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            matchesBoard && csv.errorMessage != null -> {
                Text(
                    text = "CSV unavailable",
                    style = MonoStyle,
                    color = cs.error,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                TextButton(
                    onClick = onRetryCsv,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 0.dp),
                    modifier = Modifier
                        .height(32.dp)
                        .testTag("board_csv_retry_button")
                ) {
                    Text("Retry", style = MonoStyle, fontWeight = FontWeight.SemiBold)
                }
            }
            else -> {
                Text(
                    text = "Waiting for partition CSV ($expectedName)…",
                    style = MonoStyle,
                    color = cs.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

@Composable
private fun ChipGroupHeaderRow(
    chipLabel: String,
    boardCount: Int,
    isCollapsed: Boolean,
    onToggleCollapse: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp)
            .clickable(onClick = onToggleCollapse)
            .minimumInteractiveComponentSize()
            .padding(horizontal = 4.dp, vertical = 6.dp)
            .testTag("chip_group_$chipLabel"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.weight(1f)
        ) {
            Text(
                text = chipLabel,
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold,
                color = cs.primary
            )
            Text(
                text = "($boardCount)",
                style = MonoStyle,
                color = cs.onSurfaceVariant
            )
        }
        Icon(
            imageVector = if (isCollapsed) Icons.Filled.ExpandMore else Icons.Filled.ExpandLess,
            contentDescription = if (isCollapsed) "Expand $chipLabel" else "Collapse $chipLabel",
            tint = cs.onSurfaceVariant
        )
    }
}

@Composable
private fun BoardProfileRow(
    profile: BoardProfile,
    isSelected: Boolean,
    onSelect: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val rowBg = if (isSelected) cs.primaryContainer else cs.surfaceContainerLow
    val borderColor = if (isSelected) cs.outline else cs.outlineVariant

    Surface(
        color = rowBg,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(if (isSelected) 1.5.dp else 1.dp, borderColor),
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onSelect)
            .minimumInteractiveComponentSize()
            .semantics {
                stateDescription = if (isSelected) "Selected" else "Not selected"
            }
            .testTag("board_row_${profile.boardName}_${profile.flashSizeMb}")
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            RadioButton(
                selected = isSelected,
                onClick = onSelect,
                colors = RadioButtonDefaults.colors(
                    selectedColor = cs.primary,
                    unselectedColor = cs.onSurfaceVariant
                ),
                modifier = Modifier.testTag("board_checkbox_${profile.boardName}_${profile.flashSizeMb}")
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = profile.boardName,
                    style = MaterialTheme.typography.bodyLarge,
                    fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium,
                    color = cs.onSurface
                )
                Text(
                    text = "${profile.chip} · ${profile.flashSizeMb} MB",
                    style = MonoStyle,
                    color = if (isSelected) cs.tertiary else cs.onSurfaceVariant
                )
            }
        }
    }
}
