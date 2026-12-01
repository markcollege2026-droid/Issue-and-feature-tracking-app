package io.github.markcollege2026droid.issuetracker.agenta.ui.repo

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.BugSeverity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.HeavyBugEntity

@Composable
fun HeavyBugsTab(
    uiState: RepoDetailUiState,
    viewModel: RepositoryDetailViewModel
) {
    val context = LocalContext.current
    var search by rememberSaveable { mutableStateOf("") }
    var stateFilter by rememberSaveable { mutableStateOf("all") } // all, open, closed
    var heavyOnly by rememberSaveable { mutableStateOf(false) }
    var labelFilter by rememberSaveable { mutableStateOf("") }
    var editingBug by remember { mutableStateOf<HeavyBugEntity?>(null) }
    var showCreateDialog by rememberSaveable { mutableStateOf(false) }
    var bugToDelete by remember { mutableStateOf<HeavyBugEntity?>(null) }

    val filteredBugs = remember(uiState.heavyBugs, search, stateFilter, heavyOnly, labelFilter) {
        val q = search.trim().lowercase()
        val lf = labelFilter.trim().lowercase()
        uiState.heavyBugs.filter { bug ->
            val matchesQuery = q.isEmpty() ||
                bug.title.lowercase().contains(q) ||
                bug.description.lowercase().contains(q) ||
                (bug.assignee?.lowercase()?.contains(q) == true) ||
                (bug.milestone?.lowercase()?.contains(q) == true)
            val matchesState = stateFilter == "all" || bug.githubState.equals(stateFilter, ignoreCase = true)
            val matchesHeavy = !heavyOnly || bug.isHeavyBug
            val matchesLabel = lf.isEmpty() || bug.labels.any { it.lowercase().contains(lf) }
            matchesQuery && matchesState && matchesHeavy && matchesLabel
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Summary Metrics Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                MetricCard("Heavy", uiState.bugMetrics.totalHeavy, Modifier.weight(1f))
                MetricCard("Critical", uiState.bugMetrics.critical, Modifier.weight(1f))
                MetricCard("Open", uiState.bugMetrics.open, Modifier.weight(1f))
                MetricCard("7d Upd", uiState.bugMetrics.recentlyUpdated, Modifier.weight(1f))
            }

            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text("Search issues, assignees, milestones...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp)
            )

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                FilterChip(
                    selected = heavyOnly,
                    onClick = { heavyOnly = !heavyOnly },
                    label = { Text("Heavy Bugs Only") }
                )
                listOf("all" to "All", "open" to "Open", "closed" to "Closed").forEach { (key, label) ->
                    FilterChip(
                        selected = stateFilter == key,
                        onClick = { stateFilter = key },
                        label = { Text(label) }
                    )
                }
            }

            if (filteredBugs.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("No issues or heavy bugs found.", style = MaterialTheme.typography.titleMedium)
                        TextButton(onClick = { viewModel.syncIssues() }) {
                            Text("Sync GitHub Issues")
                        }
                    }
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filteredBugs, key = { it.id }) { bug ->
                        HeavyBugCard(
                            bug = bug,
                            allowGitHubIssueCreation = uiState.allowGitHubIssueCreation,
                            onToggleHeavy = { viewModel.toggleHeavyBug(bug, it) },
                            onEdit = { editingBug = bug },
                            onDelete = { bugToDelete = bug },
                            onOpenGitHub = { url ->
                                context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                            },
                            onCreateGitHubIssue = { viewModel.createGitHubIssueForBug(bug) }
                        )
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
            Icon(Icons.Default.Add, contentDescription = "Add local heavy bug")
        }
    }

    if (showCreateDialog) {
        HeavyBugEditorDialog(
            initial = null,
            onDismiss = { showCreateDialog = false },
            onSave = { title, desc, severity, impact, repro, notes ->
                viewModel.createLocalHeavyBug(title, desc, severity, impact, repro, notes)
                showCreateDialog = false
            }
        )
    }

    editingBug?.let { bug ->
        HeavyBugEditorDialog(
            initial = bug,
            onDismiss = { editingBug = null },
            onSave = { title, desc, severity, impact, repro, notes ->
                viewModel.saveHeavyBug(
                    bug.copy(
                        title = title,
                        description = desc,
                        severity = severity,
                        impactNotes = impact,
                        reproductionSteps = repro,
                        notes = notes
                    )
                )
                editingBug = null
            }
        )
    }

    bugToDelete?.let { bug ->
        AlertDialog(
            onDismissRequest = { bugToDelete = null },
            title = { Text("Delete Heavy Bug?") },
            text = { Text("Remove '${bug.title}' from local tracking? (This does not delete GitHub issues.)") },
            confirmButton = {
                Button(onClick = {
                    viewModel.deleteHeavyBug(bug)
                    bugToDelete = null
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { bugToDelete = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun MetricCard(label: String, value: Int, modifier: Modifier = Modifier) {
    Card(
        modifier = modifier,
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(value.toString(), style = MaterialTheme.typography.titleLarge)
            Text(label, style = MaterialTheme.typography.labelSmall)
        }
    }
}

@Composable
private fun HeavyBugCard(
    bug: HeavyBugEntity,
    allowGitHubIssueCreation: Boolean,
    onToggleHeavy: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onOpenGitHub: (String) -> Unit,
    onCreateGitHubIssue: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = bug.githubIssueNumber?.let { "#$it ${bug.title}" } ?: bug.title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Heavy", style = MaterialTheme.typography.labelSmall)
                    Switch(checked = bug.isHeavyBug, onCheckedChange = onToggleHeavy)
                }
            }

            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AssistChip(onClick = {}, label = { Text("Severity: ${bug.severity.label}") })
                AssistChip(onClick = {}, label = { Text(bug.githubState.uppercase()) })
                AssistChip(onClick = {}, label = { Text(bug.syncState.label) })
                bug.assignee?.let { AssistChip(onClick = {}, label = { Text("@$it") }) }
            }

            if (bug.impactNotes.isNotBlank()) {
                Text("Impact: ${bug.impactNotes}", style = MaterialTheme.typography.bodySmall)
            }
            if (bug.reproductionSteps.isNotBlank()) {
                Text("Repro: ${bug.reproductionSteps}", style = MaterialTheme.typography.bodySmall)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                if (bug.githubHtmlUrl != null) {
                    IconButton(onClick = { onOpenGitHub(bug.githubHtmlUrl) }) {
                        Icon(Icons.Default.OpenInBrowser, contentDescription = "Open GitHub Issue")
                    }
                } else if (allowGitHubIssueCreation) {
                    IconButton(onClick = onCreateGitHubIssue) {
                        Icon(Icons.Default.CloudUpload, contentDescription = "Create GitHub Issue")
                    }
                }
                IconButton(onClick = onEdit) {
                    Icon(Icons.Default.Edit, contentDescription = "Edit bug")
                }
                IconButton(onClick = onDelete) {
                    Icon(Icons.Default.Delete, contentDescription = "Delete bug")
                }
            }
        }
    }
}

@Composable
private fun HeavyBugEditorDialog(
    initial: HeavyBugEntity?,
    onDismiss: () -> Unit,
    onSave: (String, String, BugSeverity, String, String, String) -> Unit
) {
    var title by rememberSaveable { mutableStateOf(initial?.title.orEmpty()) }
    var description by rememberSaveable { mutableStateOf(initial?.description.orEmpty()) }
    var severity by rememberSaveable { mutableStateOf(initial?.severity ?: BugSeverity.HIGH) }
    var impact by rememberSaveable { mutableStateOf(initial?.impactNotes.orEmpty()) }
    var repro by rememberSaveable { mutableStateOf(initial?.reproductionSteps.orEmpty()) }
    var notes by rememberSaveable { mutableStateOf(initial?.notes.orEmpty()) }
    var titleError by rememberSaveable { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "New Local Heavy Bug" else "Edit Heavy Bug") },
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
                Text("Severity", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    BugSeverity.entries.forEach { sev ->
                        FilterChip(
                            selected = severity == sev,
                            onClick = { severity = sev },
                            label = { Text(sev.label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Description") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = impact,
                    onValueChange = { impact = it },
                    label = { Text("Impact Notes") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = repro,
                    onValueChange = { repro = it },
                    label = { Text("Reproduction Steps") },
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = notes,
                    onValueChange = { notes = it },
                    label = { Text("Notes") },
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                if (title.isBlank()) {
                    titleError = true
                } else {
                    onSave(title, description, severity, impact, repro, notes)
                }
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
