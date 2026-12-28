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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.esp.flash.util.FlashLogger
import com.rootdeck.espdroid.espdroidflash.domain.FlashCoordinatorUiState
import com.rootdeck.espdroid.espdroidflash.domain.LogFilter
import com.rootdeck.espdroid.espdroidflash.ui.components.SectionHeader
import com.rootdeck.espdroid.espdroidflash.ui.theme.MonoStyle

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LogsScreen(
    state: FlashCoordinatorUiState,
    onSelectFilter: (LogFilter) -> Unit,
    onSearchQueryChange: (String) -> Unit,
    onToggleVerboseLogging: (Boolean) -> Unit,
    onCopyLogs: () -> Unit,
    onShareLogs: () -> Unit,
    onClearLogs: () -> Unit,
    modifier: Modifier = Modifier
) {
    val cs = MaterialTheme.colorScheme
    val filteredLogs = remember(state.logs, state.logFilter, state.logSearchQuery) {
        state.logs.filter { entry ->
            val matchesLevel = when (state.logFilter) {
                LogFilter.ALL -> true
                LogFilter.INFO -> entry.level == FlashLogger.Level.INFO
                LogFilter.WARN -> entry.level == FlashLogger.Level.WARN
                LogFilter.ERROR -> entry.level == FlashLogger.Level.ERROR
                LogFilter.PROTOCOL -> entry.level == FlashLogger.Level.VERBOSE || entry.level == FlashLogger.Level.DEBUG
            }
            val q = state.logSearchQuery.trim()
            val matchesQuery = q.isEmpty() ||
                entry.message.contains(q, ignoreCase = true) ||
                entry.category.contains(q, ignoreCase = true) ||
                (entry.errorCode?.contains(q, ignoreCase = true) == true)
            matchesLevel && matchesQuery
        }.asReversed()
    }

    Column(
        modifier = modifier
            .fillMaxSize()
            .navigationBarsPadding()
            .padding(16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Column(
            modifier = Modifier.fillMaxSize().widthIn(max = 880.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            SectionHeader(
                title = "Protocol & Session Logs (${filteredLogs.size})",
                subtitle = "Structured log ring buffer. Raw binary payloads, host paths, and device serials are redacted.",
                icon = Icons.Filled.Terminal
            )

            OutlinedTextField(
                value = state.logSearchQuery,
                onValueChange = onSearchQueryChange,
                label = { Text("Search logs by message, category, or error code") },
                leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().testTag("log_search_input")
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                LogFilter.entries.forEach { filter ->
                    FilterChip(
                        selected = state.logFilter == filter,
                        onClick = { onSelectFilter(filter) },
                        label = { Text(filter.name) },
                        colors = FilterChipDefaults.filterChipColors(
                            selectedContainerColor = cs.primaryContainer,
                            selectedLabelColor = cs.onPrimaryContainer
                        ),
                        modifier = Modifier.testTag("log_filter_${filter.name.lowercase()}")
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Opt-in Verbose SLIP Protocol Tracing",
                    style = MaterialTheme.typography.bodyMedium,
                    color = cs.onSurface,
                    modifier = Modifier.weight(1f)
                )
                Switch(
                    checked = state.settings.verboseProtocolLogging,
                    onCheckedChange = onToggleVerboseLogging,
                    modifier = Modifier.testTag("verbose_protocol_switch")
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = onCopyLogs,
                    modifier = Modifier.minimumInteractiveComponentSize().testTag("logs_copy_button")
                ) {
                    Icon(Icons.Filled.ContentCopy, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Copy Redacted Bundle")
                }
                OutlinedButton(
                    onClick = onShareLogs,
                    modifier = Modifier.minimumInteractiveComponentSize().testTag("logs_share_button")
                ) {
                    Icon(Icons.Filled.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Share Logs")
                }
                OutlinedButton(
                    onClick = onClearLogs,
                    modifier = Modifier.minimumInteractiveComponentSize().testTag("logs_clear_button")
                ) {
                    Icon(Icons.Filled.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Clear")
                }
            }

            Card(
                modifier = Modifier.fillMaxWidth().weight(1f),
                colors = CardDefaults.cardColors(containerColor = cs.surfaceContainerLow),
                border = BorderStroke(1.dp, cs.outlineVariant)
            ) {
                if (filteredLogs.isEmpty()) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text(
                            text = "No matching log entries yet.",
                            style = MaterialTheme.typography.bodyMedium,
                            color = cs.onSurfaceVariant
                        )
                    }
                } else {
                    LazyColumn(
                        modifier = Modifier.fillMaxSize().padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        items(filteredLogs) { entry ->
                            val color = when (entry.level) {
                                FlashLogger.Level.ERROR -> cs.error
                                FlashLogger.Level.WARN -> cs.secondary
                                FlashLogger.Level.INFO -> cs.onSurface
                                FlashLogger.Level.DEBUG, FlashLogger.Level.VERBOSE -> cs.onSurfaceVariant
                            }
                            Text(
                                text = entry.toString(),
                                style = MonoStyle.copy(color = color)
                            )
                            HorizontalDivider(color = cs.outlineVariant.copy(alpha = 0.5f))
                        }
                    }
                }
            }
        }
    }
}
