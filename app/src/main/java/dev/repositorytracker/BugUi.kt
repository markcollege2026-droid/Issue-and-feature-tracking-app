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
    bugs: List<HeavyBug>, issues: List<RemoteIssue>, plans: List<Feature>, includePulls: Boolean, canPublish: Boolean,
    edit: (HeavyBug) -> Unit, create: () -> Unit) {
    var imported by rememberSaveable { mutableStateOf(false) }
    var archived by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    var state by rememberSaveable { mutableStateOf("Any state") }
    var label by rememberSaveable { mutableStateOf("Any label") }
    var assignee by rememberSaveable { mutableStateOf("Any assignee") }
    var milestone by rememberSaveable { mutableStateOf("Any milestone") }
    var severity by rememberSaveable { mutableStateOf("Any severity") }
    var publish by remember { mutableStateOf<HeavyBug?>(null) }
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
                Heading("Triage overview")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Badge("${bugs.size} total")
                    Badge("${active.count { it.severity == "Critical" }} critical")
                    Badge("${active.count { (metadata[it.issueId]?.status ?: it.status) == "Open" }} open", true)
                    Badge("${active.count { maxOf(it.updatedAt, metadata[it.issueId]?.updatedAt ?: 0) >= now() - 604_800_000L }} updated in 7 days")
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(!imported, { imported = false; query = "" }, { Text("Tracked heavy bugs") })
                    FilterChip(imported, { imported = true; query = "" }, { Text("GitHub issues") })
                }
                Search(query, { query = it }, if (imported) "Search GitHub issues" else "Search heavy bugs")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    if (imported) {
                        Choice(state, listOf("Any state", "Open", "Closed"), { state = it })
                        Choice(label, listOf("Any label") + labels, { label = it })
                        Choice(assignee, listOf("Any assignee") + assignees, { assignee = it })
                        Choice(milestone, listOf("Any milestone") + milestones, { milestone = it })
                    } else {
                        Choice(severity, listOf("Any severity") + priorities, { severity = it })
                        FilterChip(archived, { archived = !archived }, { Text("Archived") })
                    }
                }
            }
        }
        if (imported) {
            if (filteredIssues.isEmpty()) item("no-issues") {
                if (eligible.isEmpty()) Empty(Icons.Outlined.ListAlt, "No imported GitHub issues", "When GitHub is connected, use Sync from GitHub to load issues for this repository.")
                else Empty(Icons.Outlined.SearchOff, "No matching GitHub issues", "Try a different search or reset the filters.", "Reset filters") {
                    query = ""; state = "Any state"; label = "Any label"; assignee = "Any assignee"; milestone = "Any milestone"
                }
            }
            items(filteredIssues, key = { "remote-${it.id}" }) { issue -> IssueCard(issue, issue.id in marked) { vm.action { mark(issue) } } }
        } else {
            if (filteredBugs.isEmpty()) item("no-bugs") {
                when {
                    query.isNotBlank() || severity != "Any severity" -> Empty(Icons.Outlined.SearchOff, "No matching heavy bugs", "Adjust your search or severity filter.", "Reset filters") { query = ""; severity = "Any severity" }
                    archived -> Empty(Icons.Outlined.Archive, "No archived bugs", "Archived bugs can be restored here.")
                    else -> Empty(Icons.Outlined.BugReport, "No heavy bugs yet", "Add a local bug or mark an imported issue as a heavy bug.", "Add a heavy bug", create)
                }
            }
            items(filteredBugs, key = { it.id }) { bug ->
                BugCard(bug, metadata[bug.issueId], plans.firstOrNull { it.id == bug.linkedItemId }?.title, { edit(bug) }, buildList {
                    add("Edit" to { edit(bug) })
                    add((if (bug.archived) "Restore" else "Archive") to { vm.action { saveBug(bug.copy(archived = !bug.archived)) }; Unit })
                    if (canPublish && repo.available && bug.issueId == null && !bug.archived && !publishing) add("Create GitHub issue" to { publish = bug })
                })
            }
        }
    }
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
                TextButton(onClick = mark, enabled = !marked) { Text(if (marked) "Already tracked" else "Mark as heavy bug") }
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
private fun BugCard(bug: HeavyBug, issue: RemoteIssue?, linked: String?, edit: () -> Unit, options: List<Pair<String, () -> Unit>>) {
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
                Badge(bug.severity, bug.severity == "Low")
                Badge(if (bug.archived) "Archived" else issue?.status ?: bug.status)
                Badge(if (bug.issueNumber == null) bug.syncStatus else "GitHub #${bug.issueNumber}")
            }
            if (issue != null) IssueMetadata(issue, showStatus = false)
            else Text("Created ${date(bug.createdAt)} · Updated ${date(bug.updatedAt)}", style = MaterialTheme.typography.bodySmall)
            if (bug.notes.isNotBlank()) Text("Impact: ${bug.notes}", maxLines = 3, overflow = TextOverflow.Ellipsis)
            if (bug.steps.isNotBlank()) Text("Reproduction: ${bug.steps}", maxLines = 3, overflow = TextOverflow.Ellipsis, style = MaterialTheme.typography.bodyMedium)
            if (linked != null) Text("Linked plan: $linked", style = MaterialTheme.typography.bodySmall)
            if (url.isNotBlank()) TextButton(onClick = { openLink(context, url) }) { Text("Open #${bug.issueNumber} on GitHub") }
        }
    }
}
