package com.rootdeck.espdroid.espdroidflash.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.esp.flash.partition.PartitionTable
import com.rootdeck.espdroid.espdroidflash.domain.BinEntryRow
import com.rootdeck.espdroid.espdroidflash.domain.FlashPlanEngine
import com.rootdeck.espdroid.espdroidflash.ui.components.formatBytesCompact
import com.rootdeck.espdroid.espdroidflash.ui.theme.MonoStyle

@Composable
fun FirmwareEntriesEditor(
    rows: List<BinEntryRow>,
    parsedPartitionTable: PartitionTable?,
    onToggleRowEnabled: (String, Boolean) -> Unit,
    onUpdateStartHex: (String, String) -> Unit,
    onUpdateEndHex: (String, String) -> Unit,
    onNormalizeHexFields: (String) -> Unit,
    onSyncRowEndToSize: (String) -> Unit,
    onAssignPartition: (String, String?) -> Unit,
    onRemoveRow: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text(
            text = "Firmware files (${rows.size})",
            style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold,
            color = cs.onSurface
        )

        if (rows.isEmpty()) {
            Surface(
                color = cs.surfaceContainerLow,
                border = BorderStroke(1.dp, cs.outlineVariant),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = Icons.Filled.Description,
                        contentDescription = null,
                        tint = cs.primary,
                        modifier = Modifier.size(22.dp)
                    )
                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = "No .bin firmware files added",
                            style = MaterialTheme.typography.titleSmall,
                            color = cs.onSurface
                        )
                        Text(
                            text = "Tap Add .BIN below, then set the Start address and End address.",
                            style = MaterialTheme.typography.bodySmall,
                            color = cs.onSurfaceVariant
                        )
                    }
                }
            }
            return
        }

        BoxWithConstraints(modifier = Modifier.fillMaxWidth()) {
            val isWideTable = maxWidth >= 600.dp

            if (isWideTable) {
                Surface(
                    color = cs.surfaceContainerLow,
                    border = BorderStroke(1.dp, cs.outlineVariant),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("wide_flash_entries_table")
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .background(cs.surfaceContainerHigh)
                                .padding(horizontal = 10.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text("Use", style = MaterialTheme.typography.labelMedium, modifier = Modifier.width(44.dp))
                            Text("BIN file", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1.4f))
                            Text("Start address", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1.1f))
                            Text("End address", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1.15f))
                            Text("Size / Status", style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1.25f))
                            Spacer(Modifier.width(48.dp))
                        }

                        rows.forEachIndexed { index, row ->
                            HorizontalDivider(color = cs.outlineVariant)
                            WideBinEntryRow(
                                index = index,
                                row = row,
                                parsedPartitionTable = parsedPartitionTable,
                                onToggleEnabled = { onToggleRowEnabled(row.id, it) },
                                onUpdateStart = { onUpdateStartHex(row.id, it) },
                                onUpdateEnd = { onUpdateEndHex(row.id, it) },
                                onNormalizeHex = { onNormalizeHexFields(row.id) },
                                onSyncRowEnd = { onSyncRowEndToSize(row.id) },
                                onAssignPartition = { onAssignPartition(row.id, it) },
                                onRemove = { onRemoveRow(row.id) }
                            )
                        }
                    }
                }
            } else {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("phone_flash_entries_cards"),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    rows.forEachIndexed { index, row ->
                        PhoneBinEntryCard(
                            index = index,
                            row = row,
                            parsedPartitionTable = parsedPartitionTable,
                            onToggleEnabled = { onToggleRowEnabled(row.id, it) },
                            onUpdateStart = { onUpdateStartHex(row.id, it) },
                            onUpdateEnd = { onUpdateEndHex(row.id, it) },
                            onNormalizeHex = { onNormalizeHexFields(row.id) },
                            onSyncRowEnd = { onSyncRowEndToSize(row.id) },
                            onAssignPartition = { onAssignPartition(row.id, it) },
                            onRemove = { onRemoveRow(row.id) }
                        )
                    }
                }
            }
        }
    }
}

private fun canSuggestCalculatedEnd(row: BinEntryRow): Boolean {
    val expected = row.expectedEndHex ?: return false
    return row.enabled &&
        row.parsedStartOffset != null &&
        row.file.byteSize > 0L &&
        !row.endOffsetExclusiveHex.trim().equals(expected, ignoreCase = true)
}

@Composable
private fun PhoneBinEntryCard(
    index: Int,
    row: BinEntryRow,
    parsedPartitionTable: PartitionTable?,
    onToggleEnabled: (Boolean) -> Unit,
    onUpdateStart: (String) -> Unit,
    onUpdateEnd: (String) -> Unit,
    onNormalizeHex: () -> Unit,
    onSyncRowEnd: () -> Unit,
    onAssignPartition: (String?) -> Unit,
    onRemove: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val isDisabled = !row.enabled
    val hasError = row.enabled && row.rowValidationError != null
    val startHasError = hasError && (row.startOffsetHex.isBlank() || row.parsedStartOffset == null || (row.parsedStartOffset % 4L) != 0L)
    val endHasError = hasError && !startHasError && (
        row.endOffsetExclusiveHex.isBlank() ||
            row.parsedEndExclusive == null ||
            (row.parsedStartOffset != null && (
                row.parsedEndExclusive <= row.parsedStartOffset ||
                    row.file.byteSize > (row.parsedEndExclusive - row.parsedStartOffset)
                )) ||
            row.rowValidationError.contains("ceiling", ignoreCase = true) ||
            row.rowValidationError.contains("capacity", ignoreCase = true)
        )

    Surface(
        color = cs.surfaceContainerLow,
        border = BorderStroke(1.dp, cs.outlineVariant),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("bin_row_card_$index")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Checkbox(
                    checked = row.enabled,
                    onCheckedChange = onToggleEnabled,
                    colors = CheckboxDefaults.colors(
                        checkedColor = cs.primary,
                        checkmarkColor = cs.onPrimary,
                        uncheckedColor = cs.onSurfaceVariant
                    ),
                    modifier = Modifier.testTag("bin_row_check_$index")
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = row.file.displayName,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = if (isDisabled) cs.onSurfaceVariant else cs.onSurface
                    )
                    Text(
                        text = buildFileSizeSummary(row),
                        style = MonoStyle,
                        color = cs.onSurfaceVariant
                    )
                }
                IconButton(
                    onClick = onRemove,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("bin_row_remove_$index")
                ) {
                    Icon(
                        imageVector = Icons.Filled.Delete,
                        contentDescription = "Remove ${row.file.displayName}",
                        tint = cs.onSurfaceVariant
                    )
                }
            }

            if (parsedPartitionTable != null && parsedPartitionTable.entries.isNotEmpty() && row.enabled) {
                PartitionSelectorButton(
                    assignedPartitionName = row.assignedPartitionName,
                    parsedPartitionTable = parsedPartitionTable,
                    onAssignPartition = onAssignPartition,
                    testTag = "bin_row_partition_$index"
                )
            }

            // Stacked vertically on phones so labels never truncate or clip
            HexAddressInput(
                label = "Start address",
                value = row.startOffsetHex,
                placeholder = "0x10000",
                supportingText = null,
                enabled = row.enabled,
                isError = startHasError,
                onValueChange = onUpdateStart,
                onFocusLost = onNormalizeHex,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("bin_row_start_$index")
            )

            HexAddressInput(
                label = "End address",
                value = row.endOffsetExclusiveHex,
                placeholder = row.expectedEndHex ?: "0x10000",
                supportingText = "Exclusive ceiling (Write = Start + size)",
                enabled = row.enabled,
                isError = endHasError,
                onValueChange = onUpdateEnd,
                onFocusLost = onNormalizeHex,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("bin_row_end_$index")
            )

            if (canSuggestCalculatedEnd(row)) {
                TextButton(
                    onClick = onSyncRowEnd,
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 2.dp),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .testTag("bin_row_sync_end_$index")
                ) {
                    Text(
                        text = "Use calculated end (${row.expectedEndHex})",
                        style = MonoStyle,
                        color = cs.primary
                    )
                }
            }

            RowValidationStatusLine(row = row)
        }
    }
}

@Composable
private fun WideBinEntryRow(
    index: Int,
    row: BinEntryRow,
    parsedPartitionTable: PartitionTable?,
    onToggleEnabled: (Boolean) -> Unit,
    onUpdateStart: (String) -> Unit,
    onUpdateEnd: (String) -> Unit,
    onNormalizeHex: () -> Unit,
    onSyncRowEnd: () -> Unit,
    onAssignPartition: (String?) -> Unit,
    onRemove: () -> Unit
) {
    val cs = MaterialTheme.colorScheme
    val hasError = row.enabled && row.rowValidationError != null
    val startHasError = hasError && (row.startOffsetHex.isBlank() || row.parsedStartOffset == null)
    val endHasError = hasError && !startHasError && row.parsedStartOffset != null

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(cs.surfaceContainerLow)
            .padding(horizontal = 10.dp, vertical = 10.dp)
            .testTag("bin_row_card_$index"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Box(modifier = Modifier.width(44.dp), contentAlignment = Alignment.Center) {
                Checkbox(
                    checked = row.enabled,
                    onCheckedChange = onToggleEnabled,
                    colors = CheckboxDefaults.colors(
                        checkedColor = cs.primary,
                        checkmarkColor = cs.onPrimary,
                        uncheckedColor = cs.onSurfaceVariant
                    ),
                    modifier = Modifier.testTag("bin_row_check_$index")
                )
            }

            Column(modifier = Modifier.weight(1.4f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = row.file.displayName,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = if (row.enabled) cs.onSurface else cs.onSurfaceVariant
                )
                if (parsedPartitionTable != null && parsedPartitionTable.entries.isNotEmpty() && row.enabled) {
                    PartitionSelectorButton(
                        assignedPartitionName = row.assignedPartitionName,
                        parsedPartitionTable = parsedPartitionTable,
                        onAssignPartition = onAssignPartition,
                        testTag = "bin_row_partition_$index"
                    )
                }
            }

            HexAddressInput(
                label = "Start address",
                value = row.startOffsetHex,
                placeholder = "0x10000",
                supportingText = null,
                enabled = row.enabled,
                isError = startHasError,
                onValueChange = onUpdateStart,
                onFocusLost = onNormalizeHex,
                modifier = Modifier
                    .weight(1.1f)
                    .testTag("bin_row_start_$index")
            )

            HexAddressInput(
                label = "End address",
                value = row.endOffsetExclusiveHex,
                placeholder = row.expectedEndHex ?: "0x10000",
                supportingText = "Exclusive ceiling",
                enabled = row.enabled,
                isError = endHasError,
                onValueChange = onUpdateEnd,
                onFocusLost = onNormalizeHex,
                modifier = Modifier
                    .weight(1.15f)
                    .testTag("bin_row_end_$index")
            )

            Column(modifier = Modifier.weight(1.25f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = formatBytesCompact(row.file.byteSize),
                    style = MonoStyle,
                    color = cs.onSurface
                )
                RowValidationStatusLine(row = row)
                if (canSuggestCalculatedEnd(row)) {
                    TextButton(
                        onClick = onSyncRowEnd,
                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp),
                        modifier = Modifier.testTag("bin_row_sync_end_$index")
                    ) {
                        Text(
                            text = "Use calculated end",
                            style = MonoStyle,
                            color = cs.primary
                        )
                    }
                }
            }

            IconButton(
                onClick = onRemove,
                modifier = Modifier
                    .width(48.dp)
                    .minimumInteractiveComponentSize()
                    .testTag("bin_row_remove_$index")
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

@Composable
private fun HexAddressInput(
    label: String,
    value: String,
    placeholder: String,
    supportingText: String?,
    enabled: Boolean,
    isError: Boolean,
    onValueChange: (String) -> Unit,
    onFocusLost: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    var hadFocus by remember { mutableStateOf(false) }

    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        label = { Text(label, maxLines = 1) },
        placeholder = { Text(placeholder, style = MonoStyle) },
        supportingText = supportingText?.let { text ->
            { Text(text, style = MaterialTheme.typography.labelSmall, color = cs.onSurfaceVariant) }
        },
        textStyle = MonoStyle,
        enabled = enabled,
        isError = isError,
        singleLine = true,
        colors = OutlinedTextFieldDefaults.colors(
            focusedContainerColor = cs.surfaceContainerHigh,
            unfocusedContainerColor = cs.surfaceContainerHigh,
            disabledContainerColor = cs.surfaceContainerHigh,
            focusedBorderColor = cs.outline,
            unfocusedBorderColor = cs.outlineVariant,
            errorBorderColor = cs.error
        ),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.Characters,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Ascii,
            imeAction = ImeAction.Done
        ),
        keyboardActions = KeyboardActions(
            onDone = { onFocusLost() }
        ),
        modifier = modifier.onFocusChanged { focus ->
            if (focus.isFocused) {
                hadFocus = true
            } else if (hadFocus) {
                hadFocus = false
                onFocusLost()
            }
        }
    )
}

@Composable
private fun PartitionSelectorButton(
    assignedPartitionName: String?,
    parsedPartitionTable: PartitionTable,
    onAssignPartition: (String?) -> Unit,
    testTag: String
) {
    val cs = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }

    Box {
        OutlinedButton(
            onClick = { expanded = true },
            border = BorderStroke(1.dp, if (assignedPartitionName != null) cs.outline else cs.outlineVariant),
            colors = androidx.compose.material3.ButtonDefaults.outlinedButtonColors(
                contentColor = if (assignedPartitionName != null) cs.primary else cs.onSurface
            ),
            modifier = Modifier
                .minimumInteractiveComponentSize()
                .testTag(testTag)
        ) {
            Text(
                text = assignedPartitionName?.let { "Partition: $it · auto-filled from CSV" }
                    ?: "Select CSV partition (optional)",
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(Modifier.width(4.dp))
            Icon(Icons.Filled.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp))
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false }
        ) {
            DropdownMenuItem(
                text = { Text("Manual address (unassigned)") },
                onClick = {
                    expanded = false
                    onAssignPartition(null)
                }
            )
            parsedPartitionTable.entries.forEach { entry ->
                DropdownMenuItem(
                    text = {
                        Column {
                            Text(entry.name, style = MaterialTheme.typography.labelLarge)
                            Text(
                                text = "${FlashPlanEngine.formatHex(entry.offset)}..${FlashPlanEngine.formatHex(entry.endOffsetExclusive)} (${formatBytesCompact(entry.size)})",
                                style = MonoStyle,
                                color = cs.onSurfaceVariant
                            )
                        }
                    },
                    onClick = {
                        expanded = false
                        onAssignPartition(entry.name)
                    },
                    modifier = Modifier.testTag("assign_partition_${entry.name}")
                )
            }
        }
    }
}

@Composable
private fun RowValidationStatusLine(row: BinEntryRow) {
    val cs = MaterialTheme.colorScheme
    when {
        !row.enabled -> {
            Text(
                text = "Excluded from flash",
                style = MaterialTheme.typography.bodySmall,
                color = cs.onSurfaceVariant
            )
        }
        row.rowValidationError != null -> {
            Row(
                verticalAlignment = Alignment.Top,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.ErrorOutline,
                    contentDescription = "Validation error",
                    tint = cs.error,
                    modifier = Modifier
                        .padding(top = 2.dp)
                        .size(16.dp)
                )
                Text(
                    text = row.rowValidationError,
                    style = MaterialTheme.typography.bodySmall,
                    color = cs.error
                )
            }
        }
        row.parsedStartOffset != null && row.parsedEndExclusive != null -> {
            val writeEnd = if (row.file.byteSize > 0L) {
                runCatching { Math.addExact(row.parsedStartOffset, row.file.byteSize) }.getOrNull()
                    ?: row.parsedEndExclusive
            } else {
                row.parsedEndExclusive
            }
            val ceilingSuffix = if (row.parsedEndExclusive > writeEnd) {
                " · ceiling ${FlashPlanEngine.formatHex(row.parsedEndExclusive)}"
            } else {
                ""
            }
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.CheckCircle,
                    contentDescription = "Valid range",
                    tint = cs.tertiary,
                    modifier = Modifier.size(16.dp)
                )
                Text(
                    text = "${FlashPlanEngine.formatHex(row.parsedStartOffset)}..${FlashPlanEngine.formatHex(writeEnd)}$ceilingSuffix",
                    style = MonoStyle,
                    color = cs.tertiary
                )
            }
        }
    }
}

private fun buildFileSizeSummary(row: BinEntryRow): String {
    val size = formatBytesCompact(row.file.byteSize)
    val chip = row.file.suggestedChipName?.let { " · $it" } ?: ""
    return "$size$chip"
}
