@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.repositorytracker

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

@Composable
fun BugsPanel(modifier: Modifier, intro: LazyListScope.() -> Unit, vm: LedgerViewModel, repo: Repo,
    bugs: List<Bug>, issues: List<RemoteIssue>, plans: List<Feature>, includePulls: Boolean, canPublish: Boolean,
    edit: (Bug) -> Unit, create: () -> Unit) {
    var imported by rememberSaveable { mutableStateOf(false) }
    var archived by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var state by rememberSaveable { mutableStateOf("Any state") }
    var label by rememberSaveable { mutableStateOf("Any label") }
    var assignee by rememberSaveable { mutableStateOf("Any assignee") }
    var milestone by rememberSaveable { mutableStateOf("Any milestone") }
    var severity by rememberSaveable { mutableStateOf("Any severity") }
    var publish by remember { mutableStateOf<Bug?>(null) }
    var resetPublish by remember { mutableStateOf<Bug?>(null) }
    var publishing by remember { mutableStateOf(false) }
    val metadata = issues.associateBy { it.id }
    val active = bugs.filterNot { it.archived }
    val eligible = issues.filter { includePulls || !it.pull }
    fun matches(s: String) = query.isBlank() || s.contains(query.trim(), true)
    fun labels(s: String) = s.split(" · ").filter { it.isNotBlank() }
    val labels = eligible.flatMap { labels(it.labels) }.distinct().sorted()
    val assignees = eligible.flatMap { labels(it.assignees) }.distinct().sorted()
    val milestones = eligible.mapNotNull { it.milestone }.distinct().sorted()
    val filteredIssues = eligible.filter { issue -> (state == "Any state" || state == issue.status) &&
        (label == "Any label" || label in labels(issue.labels)) && (assignee == "Any assignee" || assignee in labels(issue.assignees)) &&
        (milestone == "Any milestone" || milestone == issue.milestone) && matches("${issue.title} ${issue.description} #${issue.number}") }
    val filteredBugs = bugs.filter { it.archived == archived && (severity == "Any severity" || severity == it.severity) &&
        matches("${it.title} ${metadata[it.issueId]?.title.orEmpty()} ${it.description} ${it.notes} ${it.issueNumber ?: ""}") }
    val marked = bugs.mapNotNull { it.issueId }.toSet()
    LazyColumn(modifier, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 88.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        intro()
        item("triage") {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Badge("${bugs.size} total")
                    Badge("${active.count { it.severity == "Critical" }} critical")
                    Badge("${active.count { (metadata[it.issueId]?.status ?: it.status) == "Open" }} open", true)
                    Badge("${active.count { maxOf(it.updatedAt, metadata[it.issueId]?.updatedAt ?: 0) >= now() - 604_800_000L }} updated in 7 days")
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!imported, { imported = false; query = "" }, { Text("Tracked bugs") })
                    FilterChip(imported, { imported = true; query = "" }, { Text("GitHub issues") })
                }
                Search(query, { query = it }, if (imported) "Search GitHub issues" else "Search bugs")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    if (imported) {
                        Choice(state, listOf("Any state", "Open", "Closed"), { state = it })
                        Choice(label, listOf("Any label") + labels, { label = it })
                        Choice(assignee, listOf("Any assignee") + assignees, { assignee = it })
                        Choice(milestone, listOf("Any milestone") + milestones, { milestone = it })
                    } else {
                        Choice(severity, listOf("Any severity") + BugSeverity.entries.map { it.label }, { severity = it })
                        FilterChip(archived, { archived = !archived }, { Text("Archived") })
                    }
                }
            }
        }
        if (imported) {
            if (filteredIssues.isEmpty()) item("no-issues") {
                if (eligible.isEmpty()) Empty(Icons.Outlined.ListAlt, "No imported GitHub issues", "Sync from GitHub to import issues.")
                else Empty(Icons.Outlined.SearchOff, "No matching GitHub issues", "Try a different search or reset the filters.", "Reset filters") {
                    query = ""; state = "Any state"; label = "Any label"; assignee = "Any assignee"; milestone = "Any milestone"
                }
            }
            items(filteredIssues, key = { "remote-${it.id}" }) { issue -> IssueCard(issue, issue.id in marked) { vm.action { mark(issue) } } }
        } else {
            if (filteredBugs.isEmpty()) item("no-bugs") {
                when {
                    query.isNotBlank() || severity != "Any severity" -> Empty(Icons.Outlined.SearchOff, "No matching bugs", "", "Reset filters") { query = ""; severity = "Any severity" }
                    archived -> Empty(Icons.Outlined.Archive, "No archived bugs", "")
                    else -> Empty(Icons.Outlined.BugReport, "No bugs yet", "", "Add bug", create)
                }
            }
            items(filteredBugs, key = { it.id }) { bug ->
                BugCard(bug, metadata[bug.issueId], plans.firstOrNull { it.id == bug.linkedItemId }?.title, { edit(bug) }, buildList {
                    add("Edit" to { edit(bug) })
                    add((if (bug.archived) "Restore" else "Archive") to { vm.action { archiveBug(bug, !bug.archived) }; Unit })
                    if (canPublish && repo.available && bug.issueId == null && !bug.archived && !publishing) {
                        if (bug.syncStatus == PUBLISH_UNCONFIRMED) add("Allow another publish attempt" to { resetPublish = bug })
                        else add("Create GitHub issue" to { publish = bug })
                    }
                })
            }
        }
    }
    resetPublish?.let { bug -> Confirm("Allow another publish attempt?",
        "Sync first and check GitHub for an existing issue. Retrying after a successful post can create a duplicate.",
        "Allow retry", { resetPublish = null }) { resetPublish = null; vm.action { resetUnconfirmedPublish(bug) } } }
    publish?.let { bug -> Confirm("Publish to GitHub?", "Create an issue in ${repo.owner}/${repo.name} using this bug’s title, description, severity, reproduction steps, and impact notes. Anyone with repository access may see it.",
        "Create GitHub issue", { publish = null }) {
        publish = null
        publishing = true
        vm.action(after = { vm.messages.tryEmit("GitHub issue created and linked.") }) { publish(repo, bug) }
            .invokeOnCompletion { publishing = false }
    } }
}

@Composable
private fun IssueCard(issue: RemoteIssue, marked: Boolean, mark: () -> Unit) {
    val context = LocalContext.current
    OutlinedCard(shape = RoundedCornerShape(16.dp)) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Text("#${issue.number}  ${issue.title}", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            IssueMetadata(issue)
            if (issue.description.isNotBlank()) Text(issue.description, maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                if (issue.url.isNotBlank()) TextButton(onClick = { openLink(context, issue.url) }) { Text("Open on GitHub") }
                TextButton(onClick = mark, enabled = !marked) { Text(if (marked) "Already tracked" else "Track as bug") }
            }
        }
    }
}

@Composable
private fun IssueMetadata(issue: RemoteIssue, showStatus: Boolean = true) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (showStatus) Badge(issue.status, issue.status == "Open")
        if (issue.pull) Badge("Pull request")
        issue.labels.split(" · ").filter { it.isNotBlank() }.forEach { Badge(it) }
    }
    val assignee = issue.assignees.ifBlank { "Unassigned" }
    Text(if (issue.milestone == null) assignee else "$assignee · ${issue.milestone}", style = MaterialTheme.typography.bodySmall)
    Text("Created ${date(issue.createdAt)} · Updated ${date(issue.updatedAt)}", style = MaterialTheme.typography.bodySmall)
}

@Composable
private fun BugCard(bug: Bug, issue: RemoteIssue?, linked: String?, edit: () -> Unit, options: List<Pair<String, () -> Unit>>) {
    val context = LocalContext.current
    val url = issue?.url ?: bug.issueUrl.orEmpty()
    val displayedTitle = issue?.title ?: bug.title
    OutlinedCard(onClick = edit, shape = RoundedCornerShape(16.dp), colors = CardDefaults.outlinedCardColors(containerColor = MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(displayedTitle, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Options("Options for $displayedTitle", options)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                SeverityBadge(BugSeverity.from(bug.severity))
                Badge(if (bug.archived) "Archived" else issue?.status ?: bug.status)
                Badge(if (bug.issueNumber == null) bug.syncStatus else "GitHub #${bug.issueNumber}")
            }
            if (bug.syncStatus == PUBLISH_UNCONFIRMED) Text(publishUnconfirmedMessage, style = MaterialTheme.typography.bodySmall)
            if (issue != null) IssueMetadata(issue, showStatus = false)
            else Text("Created ${date(bug.createdAt)} · Updated ${date(bug.updatedAt)}", style = MaterialTheme.typography.bodySmall)
            if (bug.notes.isNotBlank()) Text("Impact: ${bug.notes}", maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (bug.steps.isNotBlank()) Text("Reproduction: ${bug.steps}", maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            if (linked != null) Text("Linked plan: $linked", style = MaterialTheme.typography.bodySmall)
            if (url.isNotBlank()) TextButton(onClick = { openLink(context, url) }) { Text("Open #${bug.issueNumber} on GitHub") }
        }
    }
}

@Composable
private fun SeverityBadge(severity: BugSeverity) {
    val colors = MaterialTheme.colorScheme
    val (background, foreground) = when (severity) {
        BugSeverity.CRITICAL -> colors.errorContainer to colors.onErrorContainer
        BugSeverity.HIGH -> colors.primaryContainer to colors.onPrimaryContainer
        BugSeverity.MEDIUM -> colors.secondaryContainer to colors.onSecondaryContainer
        BugSeverity.LOW -> colors.surfaceVariant to colors.onSurfaceVariant
    }
    Surface(color = background, contentColor = foreground, shape = RoundedCornerShape(8.dp)) {
        Text(severity.label, Modifier.padding(horizontal = 8.dp, vertical = 4.dp), style = MaterialTheme.typography.labelMedium)
    }
}
