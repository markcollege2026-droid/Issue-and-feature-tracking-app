@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.repositorytracker

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private enum class Section(val label: String) { BUGS("Bugs"), ADDITIONS("Features"), REMOVALS("Removals") }

@Composable
fun RepositoryScreen(vm: LedgerViewModel, repo: Repo, workspace: Workspace, prefs: Preferences, online: Boolean,
    readAuth: Boolean, writeAuth: Boolean, sync: SyncState, reconnect: () -> Unit) {
    val context = LocalContext.current
    val imported by vm.issues.collectAsStateWithLifecycle()
    val issues = imported.filter { it.repoId == repo.id && it.userId == repo.userId }
    val plans = workspace.features.filter { it.repoId == repo.id }
    val categories = workspace.categories.filter { it.repoId == repo.id && it.type == ADD }
    val bugs = workspace.bugs.filter { it.repoId == repo.id }
    val sample = repo.userId == SAMPLE
    var tab by rememberSaveable { mutableStateOf(Section.ADDITIONS.name) }
    val section = Section.valueOf(tab)
    var planEditor by rememberSaveable { mutableStateOf<Feature?>(null) }
    var bugEditor by rememberSaveable { mutableStateOf<Bug?>(null) }
    var initialCategory by rememberSaveable { mutableStateOf("") }
    var categoriesOpen by rememberSaveable { mutableStateOf(false) }
    val holder = rememberSaveableStateHolder()
    fun newPlan(type: String, category: Category? = null, difficulty: String = "Simple") {
        initialCategory = category?.name ?: "Uncategorized"
        planEditor = Feature(userId = repo.userId, repoId = repo.id, categoryId = category?.id.orEmpty(), type = type,
            status = if (type == ADD) "Idea" else "Proposed", difficulty = difficulty)
    }
    fun editPlan(feature: Feature) { initialCategory = categories.find { it.id == feature.categoryId }?.name ?: "Uncategorized"; planEditor = feature }
    fun newBug() { bugEditor = Bug(userId = repo.userId, repoId = repo.id) }
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        bottomBar = {
            NavigationBar(windowInsets = WindowInsets(0, 0, 0, 0)) {
                Section.entries.forEach { page ->
                    NavigationBarItem(selected = section == page, onClick = { tab = page.name },
                        modifier = Modifier.testTag("repository-tab-${page.name.lowercase()}"),
                        icon = { Icon(when (page) { Section.BUGS -> Icons.Outlined.BugReport; Section.ADDITIONS -> Icons.Outlined.AddTask; Section.REMOVALS -> Icons.Outlined.RemoveCircleOutline }, null) },
                        label = { Text(page.label, maxLines = 1, overflow = TextOverflow.Ellipsis) })
                }
            }
        },
        floatingActionButton = {
            ExtendedFloatingActionButton(
                modifier = Modifier.testTag("repository-create-item"),
                text = { Text(when (section) { Section.BUGS -> "New bug"; Section.ADDITIONS -> "New feature"; Section.REMOVALS -> "New removal" }) },
                icon = { Icon(Icons.Outlined.Add, null) }, onClick = {
                    when (section) { Section.BUGS -> newBug(); Section.ADDITIONS -> newPlan(ADD); Section.REMOVALS -> newPlan(REMOVE) }
                })
        },
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(Modifier.widthIn(max = 900.dp).fillMaxWidth().padding(horizontal = 8.dp, vertical = 5.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = vm::back) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back to repositories") }
                Text(repo.name, Modifier.weight(1f), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (repo.url.isNotBlank()) IconButton(onClick = { openLink(context, repo.url) }) { Icon(Icons.Outlined.OpenInNew, "Open repository on GitHub") }
            }
            val intro: LazyListScope.() -> Unit = {
                item("intro") {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Hero(repo.owner.uppercase(), when (section) {
                            Section.BUGS -> "Bugs"; Section.ADDITIONS -> "Features"; Section.REMOVALS -> "Removals"
                        }, repo.description.orEmpty(), Icons.Outlined.FolderOpen, listOf(
                            bugs.count { !it.archived }.toString() to "Bugs",
                            plans.count { it.type == ADD && !it.archived }.toString() to "Features",
                            plans.count { it.type == REMOVE && !it.archived }.toString() to "Removals"))
                        SyncNotice(sync, online, sample, readAuth, reconnect)
                        if (!repo.available) {
                            Text("GitHub access unavailable. You can still view cached issues and edit local records.",
                                style = MaterialTheme.typography.bodyMedium)
                        }
                        if (!sample) FlowRow(horizontalArrangement = Arrangement.spacedBy(10.dp), verticalArrangement = Arrangement.Center) {
                            OutlinedButton(onClick = { vm.refresh(repo) }, enabled = online && readAuth && repo.available && !sync.running) {
                                Icon(Icons.Outlined.Sync, null, Modifier.size(17.dp)); Spacer(Modifier.width(7.dp)); Text("Sync from GitHub")
                            }
                            Text(if (!repo.available && repo.lastSyncedAt > 0) "Last cached ${date(repo.lastSyncedAt)}" else if (sync.running && repo.available) "Syncing…" else if (repo.lastSyncedAt > 0) "Synced ${date(repo.lastSyncedAt)}" else "Not synced yet",
                                style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(top = 15.dp))
                        }
                    }
                }
            }
            val bodyModifier = Modifier.widthIn(max = 900.dp).fillMaxWidth().weight(1f)
            holder.SaveableStateProvider(tab) {
                when (section) {
                    Section.BUGS -> BugsPanel(bodyModifier, intro, vm, repo, bugs, issues, plans, prefs.pulls, online && writeAuth,
                        { bugEditor = it }, ::newBug)
                    Section.ADDITIONS -> PlansPanel(bodyModifier, intro, vm, ADD, plans, categories, ::editPlan,
                        { c, d -> newPlan(ADD, c, d) }, { categoriesOpen = true })
                    Section.REMOVALS -> PlansPanel(bodyModifier, intro, vm, REMOVE, plans, emptyList(), ::editPlan,
                        { _, _ -> newPlan(REMOVE) }, {})
                }
            }
        }
    }
    planEditor?.let { item -> key(item.id) { PlanEditor(vm, item, initialCategory, categories, plans, { planEditor = null }) } }
    bugEditor?.let { item -> key(item.id) { BugEditor(vm, item, plans, { bugEditor = null }) } }
    if (categoriesOpen) CategoryManager(vm, repo, categories) { categoriesOpen = false }
}

@Composable
private fun PlansPanel(modifier: Modifier, intro: LazyListScope.() -> Unit, vm: LedgerViewModel, type: String, all: List<Feature>,
    categories: List<Category>, edit: (Feature) -> Unit, create: (Category?, String) -> Unit, manage: () -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var status by rememberSaveable { mutableStateOf("Any status") }
    var difficulty by rememberSaveable { mutableStateOf("Any difficulty") }
    var categoryId by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(categories, categoryId) {
        if (categoryId.isNotEmpty() && categories.none { it.id == categoryId }) categoryId = ""
    }
    var priority by rememberSaveable { mutableStateOf(if (type == ADD) "Any priority" else "Any risk") }
    var archived by rememberSaveable { mutableStateOf(false) }
    var collapsed by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var selected by rememberSaveable { mutableStateOf(arrayListOf<String>()) }
    var confirm by remember { mutableStateOf<List<Feature>?>(null) }
    val adding = type == ADD
    val active = all.filter { it.type == type && it.archived == archived }
    fun reset() { query = ""; status = "Any status"; difficulty = "Any difficulty"; categoryId = ""; priority = if (adding) "Any priority" else "Any risk" }
    val hasFilters = query.isNotBlank() || status != "Any status" || difficulty != "Any difficulty" || categoryId.isNotEmpty() || !priority.startsWith("Any ")
    val visible = active.filter { (query.isBlank() || "${it.title} ${it.description} ${it.notes} ${it.reason}".contains(query.trim(), true)) &&
        (status == "Any status" || it.status == status) && (difficulty == "Any difficulty" || it.difficulty == difficulty) &&
        (categoryId.isEmpty() || it.categoryId == categoryId) && (priority.startsWith("Any ") || (if (adding) it.priority else it.risk) == priority) }
    val picked = active.filter { it.id in selected }
    val statuses = if (adding) featureStatuses else removalStatuses
    fun select(f: Feature) { selected = ArrayList(if (f.id in selected) selected - f.id else selected + f.id) }
    fun bulk(block: suspend TrackerStore.() -> Unit) { vm.action(after = { selected = arrayListOf() }, block = block) }
    val card: @Composable (Feature) -> Unit = { f ->
        val group = active.filter { it.categoryId == f.categoryId && it.difficulty == f.difficulty }
        PlanCard(f, f.id in selected, adding && picked.isNotEmpty(), { select(f) }, { edit(f) }, buildList {
            add("Edit" to { edit(f) })
            if (adding) {
                add("Select for bulk actions" to { select(f) })
                add("Duplicate" to { vm.action { save(f.copy(id = uuid(), title = "${f.title} (copy)", createdAt = now(), sortOrder = now()), categories.find { it.id == f.categoryId }?.name.orEmpty()) }; Unit })
                if (!hasFilters && group.indexOf(f) > 0) add("Move up" to { vm.action { reorderFeatures(group, f.id, -1) }; Unit })
                if (!hasFilters && group.indexOf(f) in 0 until group.lastIndex) add("Move down" to { vm.action { reorderFeatures(group, f.id, 1) }; Unit })
            }
            add((if (archived) "Restore" else "Archive") to { vm.action { bulk(listOf(f), archived = !archived) }; Unit })
            if (adding || archived) add("Delete permanently" to { confirm = listOf(f) })
        })
    }
    LazyColumn(modifier, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 88.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        intro()
        item("filters") {
            Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
                Search(query, { query = it }, if (adding) "Search features" else "Search removal plans")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                    Choice(status, listOf("Any status") + statuses, { status = it })
                    if (adding) Choice(difficulty, listOf("Any difficulty") + difficulties, { difficulty = it })
                    Choice(priority, if (adding) listOf("Any priority") + priorities else listOf("Any risk") + risks, { priority = it })
                    if (adding) Choice(categories.find { it.id == categoryId }?.name ?: "All categories", listOf("All categories") + categories.map { it.name },
                        { name -> categoryId = categories.find { it.name == name }?.id.orEmpty() })
                    FilterChip(archived, { archived = !archived; selected = arrayListOf() }, { Text("Archived") })
                }
                if (adding) TextButton(onClick = manage) { Text("Manage categories") }
                if (picked.isNotEmpty()) {
                    Text("${picked.size} selected", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Choice("Change status", statuses, { value -> bulk { bulk(picked, status = value) } })
                        Choice("Move to category", categories.map { it.name }, { name -> bulk { bulk(picked, category = categories.first { it.name == name }) } })
                        Choice("Set difficulty", difficulties, { value -> bulk { bulk(picked, difficulty = value) } })
                        TextButton(onClick = { bulk { bulk(picked, archived = !archived) } }) { Text(if (archived) "Restore" else "Archive") }
                        TextButton(onClick = { confirm = picked }) { Text("Delete") }
                        TextButton(onClick = { selected = arrayListOf() }) { Text("Clear selection") }
                    }
                }
            }
        }
        if (visible.isEmpty()) item("empty") {
            when {
                hasFilters -> Empty(Icons.Outlined.SearchOff, "No matching items", "Try another search or reset the filters.", "Reset filters", ::reset)
                archived -> Empty(Icons.Outlined.Archive, "Nothing archived", "Archived items appear here and can be restored.")
                adding && categories.isEmpty() -> Empty(Icons.Outlined.AddTask, "No features yet", "", "Add feature") { create(null, "Simple") }
                !adding -> Empty(Icons.Outlined.RemoveCircleOutline, "No removal plans yet", "", "Add removal") { create(null, "Simple") }
            }
        }
        if (!adding) items(visible, key = { it.id }) { card(it) }
        if (adding) for (diff in difficulties.filter { difficulty == "Any difficulty" || it == difficulty }) {
            val byCategory = visible.filter { it.difficulty == diff }.groupBy { it.categoryId }
            val groups = categories.filter { c -> (categoryId.isEmpty() || categoryId == c.id) &&
                ((!archived && !hasFilters) || byCategory[c.id].orEmpty().isNotEmpty() || (!archived && categoryId == c.id && query.isBlank() && status == "Any status" && priority == "Any priority")) }
            if (groups.isEmpty()) continue
            item("difficulty-$diff") {
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Heading("$diff Features"); Badge(byCategory.values.sumOf { it.size }.toString(), diff == "Simple")
                }
            }
            groups.forEach { c ->
                val entries = byCategory[c.id].orEmpty()
                val key = "$diff:${c.id}"
                val expanded = key !in collapsed
                item(key) {
                    OutlinedCard(onClick = { collapsed = ArrayList(if (expanded) collapsed + key else collapsed - key) }, shape = RoundedCornerShape(16.dp)) {
                        Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Icon(if (expanded) Icons.Outlined.ExpandMore else Icons.Outlined.ChevronRight, null)
                            Text(c.name, Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                            Badge("${entries.size} items")
                        }
                    }
                }
                if (expanded) {
                    if (entries.isEmpty() && !archived) item("add-$key") {
                        TextButton(onClick = { create(c, diff) }) { Text("Add feature to ${c.name}") }
                    }
                    items(entries, key = { it.id }) { card(it) }
                }
            }
        }
    }
    confirm?.let { targets -> Confirm("Permanently delete ${if (targets.size == 1) "this item" else "${targets.size} items"}?",
        "This removes the selected records from this device. GitHub issues and pull requests are not deleted.", "Delete permanently", { confirm = null }) {
        confirm = null; bulk { delete(targets) }
    } }
}

@Composable
private fun PlanCard(item: Feature, selected: Boolean, selecting: Boolean, select: () -> Unit, edit: () -> Unit,
    options: List<Pair<String, () -> Unit>>) {
    val context = LocalContext.current
    OutlinedCard(onClick = if (selecting) select else edit, shape = RoundedCornerShape(17.dp),
        colors = CardDefaults.outlinedCardColors(containerColor = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface)) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 9.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (selecting) Checkbox(checked = selected, onCheckedChange = { select() })
                Text(item.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Options("Options for ${item.title}", options)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (item.type == ADD) Badge(item.difficulty, item.difficulty == "Simple")
                Badge(item.status); Badge(if (item.type == ADD) "${item.priority} priority" else "${item.risk} risk")
                if (item.archived) Badge("Archived")
            }
            val description = if (item.type == REMOVE) listOf(item.reason, item.description).firstOrNull { it.isNotBlank() }
                else listOf(item.description, item.goal, item.notes).firstOrNull { it.isNotBlank() }
            if (description != null) Text(description, style = MaterialTheme.typography.bodyMedium, maxLines = 3, overflow = TextOverflow.Ellipsis)
            Text("Updated ${date(item.updatedAt)} · ${item.syncStatus}", style = MaterialTheme.typography.bodySmall)
            if (item.githubUrl.isNotBlank()) TextButton(onClick = { openLink(context, item.githubUrl) }) { Text("View GitHub link") }
        }
    }
}

@Composable
fun Options(description: String, options: List<Pair<String, () -> Unit>>) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) { Icon(Icons.Outlined.MoreVert, description) }
        DropdownMenu(expanded, { expanded = false }) {
            options.forEach { (name, action) -> DropdownMenuItem(text = { Text(name) }, onClick = { expanded = false; action() }) }
        }
    }
}

@Composable
fun Confirm(title: String, message: String, action: String, dismiss: () -> Unit, confirm: () -> Unit) {
    AlertDialog(onDismissRequest = dismiss, title = { Text(title) }, text = { Text(message) },
        confirmButton = { Button(onClick = confirm) { Text(action) } }, dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } })
}
