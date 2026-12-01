package io.github.markcollege2026droid.issuetracker.agenta.ui.repo

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalItemEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalRisk
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RemovalStatus

@Composable
fun RemovalsTab(
    uiState: RepoDetailUiState,
    viewModel: RepositoryDetailViewModel
) {
    var search by rememberSaveable { mutableStateOf("") }
    var showArchived by rememberSaveable { mutableStateOf(false) }
    var riskFilter by rememberSaveable { mutableStateOf<RemovalRisk?>(null) }
    var showCreateDialog by rememberSaveable { mutableStateOf(false) }
    var editingItem by remember { mutableStateOf<RemovalItemEntity?>(null) }
    var itemToDelete by remember { mutableStateOf<RemovalItemEntity?>(null) }

    val filtered = remember(uiState.removalItems, search, showArchived, riskFilter) {
        val q = search.trim().lowercase()
        uiState.removalItems.filter { item ->
            item.isArchived == showArchived &&
                (riskFilter == null || item.risk == riskFilter) &&
                (q.isEmpty() || item.title.lowercase().contains(q) || item.reason.lowercase().contains(q) || item.affectedComponent.lowercase().contains(q))
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text("Search items to remove...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FilterChip(
                    selected = showArchived,
                    onClick = { showArchived = !showArchived },
                    label = { Text(if (showArchived) "Archived" else "Active") }
                )
                FilterChip(
                    selected = riskFilter == null,
                    onClick = { riskFilter = null },
                    label = { Text("All Risks") }
                )
                RemovalRisk.entries.forEach { r ->
                    FilterChip(
                        selected = riskFilter == r,
                        onClick = { riskFilter = if (riskFilter == r) null else r },
                        label = { Text("Risk: ${r.label}") }
                    )
                }
            }

            if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text("No removal items tracked yet.", style = MaterialTheme.typography.titleMedium)
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filtered, key = { it.id }) { item ->
                        Card(modifier = Modifier.fillMaxWidth()) {
                            Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(item.title, style = MaterialTheme.typography.titleMedium)
                                Row(
                                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    AssistChip(onClick = {}, label = { Text("Risk: ${item.risk.label}") })
                                    AssistChip(onClick = {}, label = { Text(item.status.label) })
                                    if (item.affectedComponent.isNotBlank()) {
                                        AssistChip(onClick = {}, label = { Text(item.affectedComponent) })
                                    }
                                }
                                if (item.reason.isNotBlank()) {
                                    Text("Reason: ${item.reason}", style = MaterialTheme.typography.bodySmall)
                                }
                                if (item.replacementBehavior.isNotBlank()) {
                                    Text("Replacement: ${item.replacementBehavior}", style = MaterialTheme.typography.bodySmall)
                                }
                                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    IconButton(onClick = {
                                        viewModel.saveRemovalItem(item.copy(isArchived = !item.isArchived))
                                    }) { Icon(Icons.Default.Archive, contentDescription = "Archive") }
                                    IconButton(onClick = { editingItem = item }) {
                                        Icon(Icons.Default.Edit, contentDescription = "Edit")
                                    }
                                    IconButton(onClick = { itemToDelete = item }) {
                                        Icon(Icons.Default.Delete, contentDescription = "Delete")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = { showCreateDialog = true },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
        ) {
            Icon(Icons.Default.Add, contentDescription = "Add removal item")
        }
    }

    if (showCreateDialog) {
        RemovalEditorDialog(
            initial = null,
            onDismiss = { showCreateDialog = false },
            onSave = { title, desc, reason, risk, status, component, replacement, linked, notes ->
                viewModel.createRemovalItem(title, desc, reason, risk, status, component, replacement, linked, notes)
                showCreateDialog = false
            }
        )
    }

    editingItem?.let { item ->
        RemovalEditorDialog(
            initial = item,
            onDismiss = { editingItem = null },
            onSave = { title, desc, reason, risk, status, component, replacement, linked, notes ->
                viewModel.saveRemovalItem(
                    item.copy(
                        title = title,
                        description = desc,
                        reason = reason,
                        risk = risk,
                        status = status,
                        affectedComponent = component,
                        replacementBehavior = replacement,
                        linkedIssueOrPr = linked,
                        notes = notes
                    )
                )
                editingItem = null
            }
        )
    }

    itemToDelete?.let { item ->
        AlertDialog(
            onDismissRequest = { itemToDelete = null },
            title = { Text("Permanently Delete Removal Item?") },
            text = { Text("Delete '${item.title}' permanently? This cannot be undone.") },
            confirmButton = {
                Button(onClick = {
                    viewModel.deleteRemovalItem(item)
                    itemToDelete = null
                }) { Text("Delete Permanently") }
            },
            dismissButton = { TextButton(onClick = { itemToDelete = null }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun RemovalEditorDialog(
    initial: RemovalItemEntity?,
    onDismiss: () -> Unit,
    onSave: (String, String, String, RemovalRisk, RemovalStatus, String, String, String, String) -> Unit
) {
    var title by rememberSaveable { mutableStateOf(initial?.title.orEmpty()) }
    var description by rememberSaveable { mutableStateOf(initial?.description.orEmpty()) }
    var reason by rememberSaveable { mutableStateOf(initial?.reason.orEmpty()) }
    var risk by rememberSaveable { mutableStateOf(initial?.risk ?: RemovalRisk.MEDIUM) }
    var status by rememberSaveable { mutableStateOf(initial?.status ?: RemovalStatus.PROPOSED) }
    var component by rememberSaveable { mutableStateOf(initial?.affectedComponent.orEmpty()) }
    var replacement by rememberSaveable { mutableStateOf(initial?.replacementBehavior.orEmpty()) }
    var linked by rememberSaveable { mutableStateOf(initial?.linkedIssueOrPr.orEmpty()) }
    var notes by rememberSaveable { mutableStateOf(initial?.notes.orEmpty()) }
    var titleError by rememberSaveable { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "New Thing to Remove" else "Edit Removal Item") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it; titleError = false },
                    label = { Text("Title *") },
                    isError = titleError,
                    supportingText = if (titleError) ({ Text("Title is required") }) else null,
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Risk", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    RemovalRisk.entries.forEach { r ->
                        FilterChip(selected = risk == r, onClick = { risk = r }, label = { Text(r.label) })
                    }
                }
                Text("Status", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    RemovalStatus.entries.forEach { st ->
                        FilterChip(selected = status == st, onClick = { status = st }, label = { Text(st.label) })
                    }
                }
                OutlinedTextField(value = description, onValueChange = { description = it }, label = { Text("Description") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = reason, onValueChange = { reason = it }, label = { Text("Reason for Removal") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = component, onValueChange = { component = it }, label = { Text("Affected Component") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = replacement, onValueChange = { replacement = it }, label = { Text("Replacement Behavior") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = linked, onValueChange = { linked = it }, label = { Text("Linked GitHub Issue/PR") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = notes, onValueChange = { notes = it }, label = { Text("Notes") }, modifier = Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            Button(onClick = {
                if (title.isBlank()) {
                    titleError = true
                } else {
                    onSave(title, description, reason, risk, status, component, replacement, linked, notes)
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
