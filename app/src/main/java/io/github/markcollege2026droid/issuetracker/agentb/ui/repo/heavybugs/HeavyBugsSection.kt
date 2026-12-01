package io.github.markcollege2026droid.issuetracker.agentb.ui.repo.heavybugs

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudUpload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.HeavyBugEntity
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.BugSeverity
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.IssueState
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.BadgePill
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.SeverityBadge
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.SyncStateBadge
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.formatTimestamp
import io.github.markcollege2026droid.issuetracker.agentb.ui.repo.HeavyBugMetrics

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HeavyBugsSection(
    bugs: List<HeavyBugEntity>,
    metrics: HeavyBugMetrics,
    issueCreationEnabled: Boolean,
    draft: HeavyBugEntity?,
    onDraftChanged: (HeavyBugEntity?) -> Unit,
    onSaveBug: (HeavyBugEntity) -> Unit,
    onToggleHeavyBug: (String) -> Unit,
    onDeleteBug: (String) -> Unit,
    onPublishToGitHub: (String) -> Unit
) {
    val context = LocalContext.current
    var search by remember { mutableStateOf("") }
    var stateFilter by remember { mutableStateOf<IssueState?>(null) }
    var heavyOnly by remember { mutableStateOf(false) }
    var labelFilter by remember { mutableStateOf<String?>(null) }
    var assigneeFilter by remember { mutableStateOf<String?>(null) }
    var milestoneFilter by remember { mutableStateOf<String?>(null) }
    var confirmDeleteId by remember { mutableStateOf<String?>(null) }

    val availableLabels = remember(bugs) {
        bugs.flatMap { it.labelsCsv.split(",") }.map { it.trim() }.filter { it.isNotBlank() }.distinct().sorted()
    }
    val availableAssignees = remember(bugs) {
        bugs.mapNotNull { it.assignee }.distinct().sorted()
    }
    val availableMilestones = remember(bugs) {
        bugs.mapNotNull { it.milestone }.distinct().sorted()
    }

    val filtered = remember(bugs, search, stateFilter, heavyOnly, labelFilter, assigneeFilter, milestoneFilter) {
        val q = search.trim().lowercase()
        bugs.filter { bug ->
            (q.isEmpty() || bug.title.lowercase().contains(q) || bug.description.lowercase().contains(q) ||
                bug.impactNotes.lowercase().contains(q) || bug.reproductionSteps.lowercase().contains(q)) &&
                (stateFilter == null || bug.status == stateFilter) &&
                (!heavyOnly || bug.isHeavyBug) &&
                (labelFilter == null || bug.labelsCsv.split(",").map { it.trim() }.contains(labelFilter)) &&
                (assigneeFilter == null || bug.assignee == assigneeFilter) &&
                (milestoneFilter == null || bug.milestone == milestoneFilter)
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Summary Metrics
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            MetricCard("Heavy", metrics.total.toString(), Modifier.weight(1f))
            MetricCard("Critical", metrics.critical.toString(), Modifier.weight(1f))
            MetricCard("Open", metrics.open.toString(), Modifier.weight(1f))
            MetricCard("7d Upd", metrics.recentlyUpdated.toString(), Modifier.weight(1f))
        }

        OutlinedTextField(
            value = search,
            onValueChange = { search = it },
            placeholder = { Text("Search issues & heavy bugs...") },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 4.dp)
        )

        FlowRow(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = heavyOnly,
                onClick = { heavyOnly = !heavyOnly },
                label = { Text("Heavy Only") }
            )
            FilterChip(
                selected = stateFilter == IssueState.OPEN,
                onClick = { stateFilter = if (stateFilter == IssueState.OPEN) null else IssueState.OPEN },
                label = { Text("Open") }
            )
            FilterChip(
                selected = stateFilter == IssueState.CLOSED,
                onClick = { stateFilter = if (stateFilter == IssueState.CLOSED) null else IssueState.CLOSED },
                label = { Text("Closed") }
            )
            availableLabels.take(4).forEach { label ->
                FilterChip(
                    selected = labelFilter == label,
                    onClick = { labelFilter = if (labelFilter == label) null else label },
                    label = { Text(label) }
                )
            }
            availableAssignees.take(2).forEach { assignee ->
                FilterChip(
                    selected = assigneeFilter == assignee,
                    onClick = { assigneeFilter = if (assigneeFilter == assignee) null else assignee },
                    label = { Text("@$assignee") }
                )
            }
            availableMilestones.take(2).forEach { ms ->
                FilterChip(
                    selected = milestoneFilter == ms,
                    onClick = { milestoneFilter = if (milestoneFilter == ms) null else ms },
                    label = { Text(ms) }
                )
            }
        }

        if (filtered.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("No issues or heavy bugs yet", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "Sync GitHub issues or tap + to create a local heavy bug.",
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
                items(filtered, key = { it.id }) { bug ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = buildString {
                                        bug.issueNumber?.let { append("#$it ") }
                                        append(bug.title)
                                    },
                                    style = MaterialTheme.typography.titleSmall,
                                    modifier = Modifier.weight(1f)
                                )
                                IconButton(onClick = { onDraftChanged(bug) }) {
                                    Icon(Icons.Default.Edit, contentDescription = "Edit bug")
                                }
                                IconButton(onClick = { confirmDeleteId = bug.id }) {
                                    Icon(Icons.Default.Delete, contentDescription = "Delete bug")
                                }
                            }

                            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                if (bug.isHeavyBug) {
                                    SeverityBadge(bug.severity)
                                }
                                BadgePill(
                                    text = bug.status.label,
                                    icon = null,
                                    containerColor = MaterialTheme.colorScheme.primaryContainer,
                                    contentColor = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                                SyncStateBadge(bug.syncState)
                                bug.assignee?.let {
                                    BadgePill(
                                        text = "@$it",
                                        icon = null,
                                        containerColor = MaterialTheme.colorScheme.surfaceVariant,
                                        contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                bug.labelsCsv.split(",").map { it.trim() }.filter { it.isNotBlank() }.forEach { label ->
                                    BadgePill(
                                        text = label,
                                        icon = null,
                                        containerColor = MaterialTheme.colorScheme.secondaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                                    )
                                }
                            }

                            if (bug.impactNotes.isNotBlank()) {
                                Text("Impact: ${bug.impactNotes}", style = MaterialTheme.typography.bodySmall)
                            }
                            if (bug.reproductionSteps.isNotBlank()) {
                                Text("Repro: ${bug.reproductionSteps}", style = MaterialTheme.typography.bodySmall)
                            }

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text("Heavy Bug", style = MaterialTheme.typography.labelSmall)
                                    Spacer(Modifier.width(6.dp))
                                    Switch(
                                        checked = bug.isHeavyBug,
                                        onCheckedChange = { onToggleHeavyBug(bug.id) }
                                    )
                                }
                                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                    if (bug.githubUrl != null) {
                                        TextButton(onClick = {
                                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(bug.githubUrl)))
                                        }) {
                                            Icon(Icons.Default.OpenInBrowser, contentDescription = null)
                                            Spacer(Modifier.width(4.dp))
                                            Text("GitHub")
                                        }
                                    } else if (issueCreationEnabled) {
                                        OutlinedButton(onClick = { onPublishToGitHub(bug.id) }) {
                                            Icon(Icons.Default.CloudUpload, contentDescription = null)
                                            Spacer(Modifier.width(4.dp))
                                            Text("Publish")
                                        }
                                    }
                                }
                            }

                            Text(
                                text = "Updated: ${formatTimestamp(bug.updatedAt)}",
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
        HeavyBugEditorDialog(
            bug = draft,
            onUpdateDraft = onDraftChanged,
            onDismiss = { onDraftChanged(null) },
            onSave = onSaveBug
        )
    }

    if (confirmDeleteId != null) {
        AlertDialog(
            onDismissRequest = { confirmDeleteId = null },
            title = { Text("Delete Bug?") },
            text = { Text("This removes the local bug record from this device.") },
            confirmButton = {
                Button(onClick = {
                    onDeleteBug(confirmDeleteId!!)
                    confirmDeleteId = null
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteId = null }) { Text("Cancel") }
            }
        )
    }
}

@Composable
private fun MetricCard(label: String, value: String, modifier: Modifier = Modifier) {
    Card(modifier = modifier) {
        Column(
            modifier = Modifier.padding(10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Text(value, style = MaterialTheme.typography.titleMedium)
            Text(label, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun HeavyBugEditorDialog(
    bug: HeavyBugEntity,
    onUpdateDraft: (HeavyBugEntity) -> Unit,
    onDismiss: () -> Unit,
    onSave: (HeavyBugEntity) -> Unit
) {
    var titleError by remember { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (bug.title.isBlank()) "New Heavy Bug" else "Edit Heavy Bug") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = bug.title,
                    onValueChange = {
                        titleError = null
                        onUpdateDraft(bug.copy(title = it))
                    },
                    label = { Text("Title *") },
                    isError = titleError != null,
                    supportingText = titleError?.let { err -> { Text(err) } },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Text("Severity", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    BugSeverity.entries.forEach { sev ->
                        FilterChip(
                            selected = bug.severity == sev,
                            onClick = { onUpdateDraft(bug.copy(severity = sev)) },
                            label = { Text(sev.label) }
                        )
                    }
                }
                OutlinedTextField(
                    value = bug.impactNotes,
                    onValueChange = { onUpdateDraft(bug.copy(impactNotes = it)) },
                    label = { Text("Impact Notes") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = bug.reproductionSteps,
                    onValueChange = { onUpdateDraft(bug.copy(reproductionSteps = it)) },
                    label = { Text("Reproduction Steps") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = bug.description,
                    onValueChange = { onUpdateDraft(bug.copy(description = it)) },
                    label = { Text("Description") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = bug.notes,
                    onValueChange = { onUpdateDraft(bug.copy(notes = it)) },
                    label = { Text("Notes") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        },
        confirmButton = {
            Button(onClick = {
                if (bug.title.isBlank()) {
                    titleError = "Title is required"
                } else {
                    onSave(bug)
                }
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}
