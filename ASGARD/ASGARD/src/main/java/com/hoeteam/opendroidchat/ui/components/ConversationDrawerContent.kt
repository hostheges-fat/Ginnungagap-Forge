/*
OpenDroidChat Conversation Drawer Content
Copyright (C) 2025-2026 HOE Team. All rights reserved.
The source code is open-sourced under the MIT License.
*/
package com.hoeteam.opendroidchat.ui.components

import android.text.format.DateFormat
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.hoeteam.opendroidchat.R
import com.hoeteam.opendroidchat.data.ConversationHistoryState
import com.hoeteam.opendroidchat.data.ConversationSummary
import java.util.Calendar
import java.util.Date

@Composable
fun ConversationDrawerContent(
    historyState: ConversationHistoryState,
    activeConversationId: String?,
    isGenerating: Boolean,
    onNewConversation: () -> Unit,
    onOpenConversation: (ConversationSummary) -> Unit,
    onDeleteConversation: (ConversationSummary) -> Unit,
    onClearAllConversations: () -> Unit,
    onRetryHistory: () -> Unit,
    onRenameConversation: (ConversationSummary, String) -> Unit,
    onTogglePinConversation: (ConversationSummary) -> Unit,
    onOpenSettings: () -> Unit
) {
    val context = LocalContext.current
    val dateFormatter = remember(context) { DateFormat.getMediumDateFormat(context) }
    var conversationToDelete by remember { mutableStateOf<ConversationSummary?>(null) }
    var conversationToRename by remember { mutableStateOf<ConversationSummary?>(null) }
    var renameText by rememberSaveable { mutableStateOf("") }
    var showClearAllDialog by remember { mutableStateOf(false) }
    var searchQuery by rememberSaveable { mutableStateOf("") }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(28.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Filled.History, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
            Spacer(Modifier.width(10.dp))
            Text(
                stringResource(R.string.history_title),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onOpenSettings) {
                Icon(
                    Icons.Filled.Settings,
                    contentDescription = stringResource(R.string.nav_settings),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Spacer(Modifier.height(16.dp))
        FilledTonalButton(
            onClick = onNewConversation,
            enabled = !isGenerating,
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth().testTag("history_new_conversation")
        ) {
            Icon(Icons.Filled.Add, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.chat_new_conversation))
        }

        if (isGenerating) {
            Text(stringResource(R.string.history_busy),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 8.dp))
        }
        Spacer(Modifier.height(12.dp))

        AppTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            modifier = Modifier.fillMaxWidth(),
            textFieldModifier = Modifier.testTag("history_search"),
            singleLine = true,
            placeholder = stringResource(R.string.history_search_hint),
            leadingIcon = { Icon(Icons.Filled.Search, contentDescription = null) }
        )
        Spacer(Modifier.height(8.dp))

        Box(modifier = Modifier.fillMaxWidth().weight(1f)) {
            when (val state = historyState) {
                ConversationHistoryState.Loading -> HistoryLoadingState(Modifier.fillMaxSize())
                ConversationHistoryState.Failed -> {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            stringResource(R.string.history_load_failed),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = onRetryHistory) {
                            Text(stringResource(R.string.history_retry))
                        }
                    }
                }
                is ConversationHistoryState.Loaded -> {
                    val query = searchQuery.trim()
                    val filtered = remember(state.conversations, query) {
                        if (query.isEmpty()) state.conversations else state.conversations.filter {
                            it.title.contains(query, ignoreCase = true) ||
                                it.preview.contains(query, ignoreCase = true)
                        }
                    }
                    when {
                        state.conversations.isEmpty() -> {
                            Text(
                                stringResource(R.string.history_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 16.dp)
                                    .testTag("history_empty_state")
                            )
                        }
                        filtered.isEmpty() -> {
                            Text(
                                stringResource(R.string.history_no_search_results),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp)
                            )
                        }
                        else -> {
                            val pinned = filtered.filter { it.isPinned }
                            val recent = filtered.filterNot { it.isPinned }
                            val groupedByDay = remember(recent) {
                                recent.groupBy { localDayStart(it.updatedAt) }
                            }
                            val days = remember(groupedByDay) { groupedByDay.keys.sortedDescending() }

                            LazyColumn(
                                modifier = Modifier.fillMaxSize(),
                                contentPadding = PaddingValues(bottom = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                if (pinned.isNotEmpty()) {
                                    item(key = "history-section-pinned") {
                                        HistorySectionHeader(stringResource(R.string.history_pinned))
                                    }
                                    items(pinned, key = { "history-${it.id}" }) { summary ->
                                        ConversationRow(
                                            summary, activeConversationId, isGenerating,
                                            onOpen = { onOpenConversation(summary) },
                                            onDelete = { conversationToDelete = summary },
                                            onRename = {
                                                renameText = summary.title
                                                conversationToRename = summary
                                            },
                                            onTogglePin = { onTogglePinConversation(summary) }
                                        )
                                    }
                                }
                                days.forEach { day ->
                                    val summaries = groupedByDay[day].orEmpty()
                                    item(key = "history-section-day-$day") {
                                        val label = when {
                                            DateUtils.isToday(day) -> stringResource(R.string.history_today)
                                            isYesterday(day) -> stringResource(R.string.history_yesterday)
                                            else -> dateFormatter.format(Date(day))
                                        }
                                        HistorySectionHeader(label)
                                    }
                                    items(summaries, key = { "history-${it.id}" }) { summary ->
                                        ConversationRow(
                                            summary, activeConversationId, isGenerating,
                                            onOpen = { onOpenConversation(summary) },
                                            onDelete = { conversationToDelete = summary },
                                            onRename = {
                                                renameText = summary.title
                                                conversationToRename = summary
                                            },
                                            onTogglePin = { onTogglePinConversation(summary) }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        HorizontalDivider()
        val hasHistory = (historyState as? ConversationHistoryState.Loaded)
            ?.conversations?.isNotEmpty() == true
        TextButton(
            onClick = { showClearAllDialog = true },
            enabled = hasHistory && !isGenerating,
            modifier = Modifier.fillMaxWidth().testTag("history_clear_all")
        ) {
            Icon(Icons.Filled.DeleteSweep, contentDescription = null, modifier = Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(stringResource(R.string.history_clear_all))
        }
        Spacer(Modifier.height(12.dp))
    }

    conversationToRename?.let { target ->
        AlertDialog(
            onDismissRequest = { conversationToRename = null },
            shape = RoundedCornerShape(20.dp),
            title = { Text(stringResource(R.string.history_rename_title)) },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    modifier = Modifier.fillMaxWidth().testTag("history_rename_input"),
                    singleLine = true,
                    label = { Text(stringResource(R.string.history_rename)) }
                )
            },
            confirmButton = {
                TextButton(
                    enabled = renameText.isNotBlank() && renameText.trim() != target.title,
                    onClick = {
                        onRenameConversation(target, renameText.trim())
                        conversationToRename = null
                    },
                    modifier = Modifier.testTag("history_rename_confirm")
                ) { Text(stringResource(R.string.history_rename_save)) }
            },
            dismissButton = {
                TextButton(onClick = { conversationToRename = null }) {
                    Text(stringResource(R.string.history_cancel))
                }
            }
        )
    }

    conversationToDelete?.let { target ->
        AlertDialog(
            onDismissRequest = { conversationToDelete = null },
            shape = RoundedCornerShape(20.dp),
            title = { Text(stringResource(R.string.history_delete_confirm_title), fontWeight = FontWeight.Bold) },
            text = {
                Text(stringResource(
                    R.string.history_delete_confirm_message,
                    target.title.ifBlank { stringResource(R.string.history_untitled) }
                ))
            },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteConversation(target)
                    conversationToDelete = null
                }, modifier = Modifier.testTag("history_delete_confirm")) {
                    Text(stringResource(R.string.history_delete_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { conversationToDelete = null }) {
                    Text(stringResource(R.string.history_cancel))
                }
            }
        )
    }

    if (showClearAllDialog) {
        AlertDialog(
            onDismissRequest = { showClearAllDialog = false },
            shape = RoundedCornerShape(20.dp),
            title = { Text(stringResource(R.string.history_clear_all_confirm_title), fontWeight = FontWeight.Bold) },
            text = { Text(stringResource(R.string.history_clear_all_confirm_message)) },
            confirmButton = {
                TextButton(onClick = {
                    onClearAllConversations()
                    showClearAllDialog = false
                }, modifier = Modifier.testTag("history_clear_all_confirm")) {
                    Text(stringResource(R.string.history_clear_all_confirm), color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearAllDialog = false }) {
                    Text(stringResource(R.string.history_cancel))
                }
            }
        )
    }
}

@Composable
private fun HistoryLoadingState(modifier: Modifier = Modifier) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(top = 8.dp)
            .testTag("history_loading_state"),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        repeat(4) { index ->
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Box(
                    Modifier
                        .fillMaxWidth(if (index % 2 == 0) 0.76f else 0.58f)
                        .height(16.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerHighest)
                )
                Box(
                    Modifier
                        .fillMaxWidth(if (index % 2 == 0) 0.98f else 0.84f)
                        .height(12.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(MaterialTheme.colorScheme.surfaceContainerLow)
                )
            }
        }
    }
}

@Composable
private fun HistorySectionHeader(text: String) {
    Text(text, style = MaterialTheme.typography.labelLarge,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(top = 10.dp, bottom = 2.dp))
}

@Composable
private fun ConversationRow(
    summary: ConversationSummary,
    activeConversationId: String?,
    isGenerating: Boolean,
    onOpen: () -> Unit,
    onDelete: () -> Unit,
    onRename: () -> Unit,
    onTogglePin: () -> Unit
) {
    ConversationListItem(
        summary = summary,
        isActive = summary.id == activeConversationId,
        onClick = onOpen,
        onRename = onRename,
        onTogglePin = onTogglePin,
        onDelete = onDelete,
        enabled = !isGenerating
    )
}

private fun localDayStart(timestamp: Long): Long {
    val calendar = Calendar.getInstance().apply { timeInMillis = timestamp }
    calendar.set(Calendar.HOUR_OF_DAY, 0)
    calendar.set(Calendar.MINUTE, 0)
    calendar.set(Calendar.SECOND, 0)
    calendar.set(Calendar.MILLISECOND, 0)
    return calendar.timeInMillis
}

private fun isYesterday(dayStart: Long): Boolean {
    val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
    return localDayStart(yesterday.timeInMillis) == dayStart
}
