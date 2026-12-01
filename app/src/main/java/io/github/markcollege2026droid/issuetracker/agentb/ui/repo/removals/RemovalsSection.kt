package io.github.markcollege2026droid.issuetracker.agentb.ui.repo.removals

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.RemovalItemEntity
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RemovalRisk
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RemovalStatus
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.BadgePill
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.RiskBadge
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.SyncStateBadge
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.formatTimestamp

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun RemovalsSection(
    items: List<RemovalItemEntity>,
    draft: RemovalItemEntity?,
    onDraftChanged: (RemovalItemEntity?) -> Unit,
    onSaveItem: (RemovalItemEntity) -> Unit,
    onToggleArchive: (String) -> Unit,
    onDeleteItem: (String) -> Unit
) {
    var search by remember { mutableStateOf("") }
    var riskFilter by remember { mutableStateOf<RemovalRisk?>(null) }
    var statusFilter by remember { mutableStateOf<RemovalStatus?>(null) }
    var showArchived by remember { mutableStateOf(false) }
    var confirmDeleteId by remember { mutableStateOf<String?>(null) }

    val filtered = remember(items, search, riskFilter, statusFilter, showArchived) {
        val q = search.trim().lowercase()
        items.filter { item ->
            item.isArchived == showArchived &&
                (riskFilter == null || item.risk == riskFilter) &&
                (statusFilter == null || item.status == statusFilter) &&
                (q.isEmpty() || item.title.lowercase().contains(q) ||
                    item.reason.lowercase().contains(q) ||
                    item.affectedComponent.lowercase().contains(q))
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            placeholder = { Text("Search items to remove...") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp)
        )

        FlowRow(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = showArchived,
                onClick = { showArchived = !showArchived },
                label = { Text(if (showArchived) "Archived" else "Active") }
            )
            RemovalRisk.entries.forEach { risk ->
                FilterChip(
                    selected = riskFilter == risk,
                    onClick = { riskFilter = if (riskFilter == risk) null else risk },
                    label = { Text("Risk: ${risk.label}") }
                )
            }
            RemovalStatus.entries.take(3).forEach { st ->
                FilterChip(
                    selected = statusFilter == st,
                    onClick = { statusFilter = if (statusFilter == st) null else st },
                    label = { Text(st.label) }
                )
            }
        }

        if (filtered.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("No removal items yet", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "Track deprecated features, unused components, or behaviors to remove.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(filtered, key = { it.id }) { item ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = item.title,
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = { onDraftChanged(item) }) {
                                    Icon(Icons.Default.Edit, contentDescription = "Edit")
                                }
                                IconButton(onClick = { onToggleArchive(item.id) }) {
                                    Icon(Icons.Default.Archive, contentDescription = "Archive")
                                }
                                IconButton(onClick = { confirmDeleteId = item.id }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete")
                                }
                            }

                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                RiskBadge(item.risk)
                                BadgePill(
                                    text = item.status.label,
                                    icon = null,
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                SyncStateBadge(item.syncState)
                            }

                            if (item.reason.isNotBlank()) {
                                Text("Reason: ${item.reason}", style = MaterialTheme.typography.bodySmall)
                            }
                            if (item.affectedComponent.isNotBlank()) {
                                Text("Component: ${item.affectedComponent}", style = MaterialTheme.typography.bodySmall)
                            }
                            if (item.replacementBehavior.isNotBlank()) {
                                Text("Replacement: ${item.replacementBehavior}", style = MaterialTheme.typography.bodySmall)
                            }
                            Text(
                                text = "Updated: ${formatTimestamp(item.updatedAt)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }
            }
        }
    }

    if (draft != null) {
        RemovalEditorDialog(
            item = draft,
            onUpdateDraft = onDraftChanged,
            onDismiss = { onDraftChanged(null) },
            onSave = onSaveItem
        )
    }

    if (confirmDeleteId != null) {
        AlertDialog(
            onDismissRequest = { confirmDeleteId = null },
            title = { Text("Permanently Delete Item?") },
            text = { Text("This permanently deletes this removal item from local storage.") },
            confirmButton = {
                Button(onClick = {
                    onDeleteItem(confirmDeleteId!!)
                    confirmDeleteId = null
                }) { Text("Delete") }
            },
            dismissButton = { TextButton(onClick = { confirmDeleteId = null }) { Text("Cancel") } }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RemovalEditorDialog(
    item: RemovalItemEntity,
    onUpdateDraft: (RemovalItemEntity) -> Unit,
    onDismiss: () -> Unit,
    onSave: (RemovalItemEntity) -> Unit
) {
    var titleError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (item.title.isBlank()) "New Item to Remove" else "Edit Removal Item") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = item.title,
                    onValueChange = {
                        titleError = null
                        onUpdateDraft(item.copy(title = it))
                    },
                    label = { Text("Title *") },
                    isError = titleError != null,
                    supportingText = titleError?.let { err -> { Text(err) } },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = item.reason,
                    onValueChange = { onUpdateDraft(item.copy(reason = it)) },
                    label = { Text("Reason for Removal") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Risk", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RemovalRisk.entries.forEach { risk ->
                        FilterChip(
                            selected = item.risk == risk,
                            onClick = { onUpdateDraft(item.copy(risk = risk)) },
                            label = { Text(risk.label) }
                        )
                    }
                }
                Text("Status", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RemovalStatus.entries.forEach { st ->
                        FilterChip(
                            selected = item.status == st,
                            onClick = { onUpdateDraft(item.copy(status = st)) },
                            label = { Text(st.label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = item.affectedComponent,
                    onValueChange = { onUpdateDraft(item.copy(affectedComponent = it)) },
                    label = { Text("Affected Component") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = item.replacementBehavior,
                    onValueChange = { onUpdateDraft(item.copy(replacementBehavior = it)) },
                    label = { Text("Replacement Behavior") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = item.linkedIssueOrPr,
                    onValueChange = { onUpdateDraft(item.copy(linkedIssueOrPr = it)) },
                    label = { Text("Linked GitHub Issue/PR") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = item.notes,
                    onValueChange = { onUpdateDraft(item.copy(notes = it)) },
                    label = { Text("Notes") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                if (item.title.isBlank()) {
                    titleError = "Title is required"
                } else {
                    onSave(item)
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
