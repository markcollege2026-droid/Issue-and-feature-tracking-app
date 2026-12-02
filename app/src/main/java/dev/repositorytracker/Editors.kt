@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class, androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
package dev.repositorytracker

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

@Composable
fun PlanEditor(vm: LedgerViewModel, initial: Feature, initialCategory: String, categories: List<Category>, plans: List<Feature>, close: () -> Unit) {
    var value by rememberSaveable { mutableStateOf(initial) }
    var category by rememberSaveable { mutableStateOf(initialCategory) }
    var details by rememberSaveable { mutableStateOf(initial.title.isNotBlank()) }
    var attempted by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveError by rememberSaveable { mutableStateOf<String?>(null) }
    val removing = value.type == REMOVE
    val hard = value.difficulty == "Hard" && !removing
    val validationCategory = category.ifBlank { "Uncategorized" }
    val errors = if (attempted) featureErrors(value, validationCategory) else emptySet()
    val simpleLinks = plans.filter { it.type == ADD && it.difficulty == "Simple" && it.id != initial.id }
    val action = if (initial.title.isBlank()) "New" else "Edit"
    EditorSheet("$action ${if (removing) "removal" else "feature"}", value != initial || category != initialCategory, saving, close, error = saveError, save = {
        saveError = null
        attempted = true
        if (featureErrors(value, validationCategory).isEmpty()) {
            saving = true
            vm.action(after = close, onError = { saveError = it }) { save(value, validationCategory) }.invokeOnCompletion { saving = false }
        } else details = true
    }) {
        Field(value.title, { value = value.copy(title = it) }, "Title", "Title" in errors, true, limit = 200)
        if (removing) {
            Picker("Status", value.status, removalStatuses) { value = value.copy(status = it) }
            Picker("Risk", value.risk, risks) { value = value.copy(risk = it) }
            Field(value.description, { value = value.copy(description = it) }, "Description")
            Field(value.reason, { value = value.copy(reason = it) }, "Reason for removal")
            Field(value.area, { value = value.copy(area = it) }, "Affected area or component")
            Field(value.replacement, { value = value.copy(replacement = it) }, "Replacement behavior (optional)")
        } else {
            Text("Category", style = MaterialTheme.typography.labelLarge)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                Choice("Choose an existing category", (listOf("Uncategorized") + categories.map { it.name }).distinct(), { category = it })
            }
            Field(category, { category = it }, "Category name (type to create)", single = true, limit = 80)
            Picker("Difficulty", value.difficulty, difficulties) { value = value.copy(difficulty = it) }
            if (!hard) TextButton(onClick = { details = !details }) { Text(if (details) "Hide planning details" else "Add planning details") }
            if (hard || details) {
                Picker("Status", value.status, featureStatuses) { value = value.copy(status = it) }
                Picker("Priority", value.priority, priorities) { value = value.copy(priority = it) }
                Field(value.description, { value = value.copy(description = it) }, "Description")
                if (hard) {
                    Field(value.goal, { value = value.copy(goal = it) }, "Problem or goal", "Problem or goal" in errors)
                    Field(value.approach, { value = value.copy(approach = it) }, "Proposed approach", "Proposed approach" in errors)
                    Field(value.area, { value = value.copy(area = it) }, "Affected areas", "Affected areas" in errors)
                    Field(value.blockers, { value = value.copy(blockers = it) }, "Dependencies or blockers (if any)")
                    LinkPicker("Linked simple feature", value.linkedSimpleId, simpleLinks) { value = value.copy(linkedSimpleId = it) }
                }
                Field(value.criteria, { value = value.copy(criteria = it) }, "Acceptance criteria", "Acceptance criteria" in errors)
                Field(value.effort, { value = value.copy(effort = it) }, "Estimated effort", "Estimated effort" in errors, true, limit = 100)
                Field(value.target, { value = value.copy(target = it) }, "Target version or milestone", single = true, limit = 100)
            }
        }
        if (removing || hard || details) {
            Field(value.githubUrl, { value = value.copy(githubUrl = it) }, "GitHub issue or pull request URL", "GitHub URL" in errors, true,
                "Enter a GitHub issue or pull request URL.", 500)
            Field(value.notes, { value = value.copy(notes = it) }, "Notes")
        }
        if (initial.title.isNotBlank()) Text("Created ${date(initial.createdAt)} · Updated ${date(initial.updatedAt)}", style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
fun BugEditor(vm: LedgerViewModel, initial: Bug, plans: List<Feature>, close: () -> Unit) {
    var value by rememberSaveable { mutableStateOf(initial) }
    var attempted by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var saveError by rememberSaveable { mutableStateOf<String?>(null) }
    EditorSheet(if (initial.title.isBlank()) "New bug" else "Edit bug", value != initial, saving, close, error = saveError, save = {
        saveError = null
        attempted = true
        if (value.title.isNotBlank()) {
            saving = true
            vm.action(after = close, onError = { saveError = it }) { saveBug(value) }.invokeOnCompletion { saving = false }
        }
    }, tag = "bug-editor") {
        if (value.issueId == null) Field(value.title, { value = value.copy(title = it) }, "Title", attempted && value.title.isBlank(), true, limit = 200, tag = "bug-title")
        else Text("GitHub #${value.issueNumber}: ${value.title}", style = MaterialTheme.typography.titleMedium)
        val severity = BugSeverity.from(value.severity)
        Picker("Severity", severity.label, BugSeverity.entries.map { it.label }) { value = value.copy(severity = it) }
        Text(severity.definition, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (value.issueId == null) {
            Picker("Status", value.status, listOf("Open", "Closed")) { value = value.copy(status = it) }
            Field(value.description, { value = value.copy(description = it) }, "Description")
        }
        Field(value.notes, { value = value.copy(notes = it) }, "Impact notes")
        Field(value.steps, { value = value.copy(steps = it) }, "Reproduction steps")
        LinkPicker("Linked feature or removal", value.linkedItemId, plans) { value = value.copy(linkedItemId = it) }
    }
}

@Composable
private fun EditorSheet(title: String, dirty: Boolean, saving: Boolean, close: () -> Unit, error: String?, save: () -> Unit, tag: String? = null,
    content: @Composable ColumnScope.() -> Unit) {
    var discard by rememberSaveable { mutableStateOf(false) }
    val latestDirty by rememberUpdatedState(dirty)
    val latestSaving by rememberUpdatedState(saving)
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true, confirmValueChange = { next ->
        if (next == SheetValue.Hidden && (latestDirty || latestSaving)) {
            if (!latestSaving) discard = true
            false
        } else true
    })
    fun requestClose() { if (!saving) { if (dirty) discard = true else close() } }
    ModalBottomSheet(onDismissRequest = ::requestClose, sheetState = sheet, sheetMaxWidth = 640.dp) {
        Column((if (tag != null) Modifier.testTag(tag) else Modifier).fillMaxWidth().fillMaxHeight(.9f).imePadding().padding(horizontal = 20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(Modifier.weight(1f)) { Heading(title) }
                IconButton(onClick = ::requestClose, enabled = !saving) { Icon(Icons.Outlined.Close, "Close editor") }
            }
            HorizontalDivider()
            Column(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
            if (error != null) Text(error, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
            Button(onClick = save, enabled = !saving, modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)) { Text(if (saving) "Saving…" else "Save") }
        }
    }
    if (discard) Confirm("Discard unsaved changes?", "Unsaved changes will be lost.", "Discard changes", { discard = false }, close)
}

@Composable
private fun Field(value: String, change: (String) -> Unit, label: String, error: Boolean = false,
    single: Boolean = false, errorText: String = "$label is required.", limit: Int = 3000, tag: String? = null) {
    OutlinedTextField(value, { change(it.take(limit)) }, modifier = (if (tag != null) Modifier.testTag(tag) else Modifier).fillMaxWidth(), label = { Text(label) }, singleLine = single,
        minLines = if (single) 1 else 2, maxLines = if (single) 1 else 5, isError = error,
        supportingText = if (error) ({ Text(errorText) }) else null)
}

@Composable
private fun Picker(label: String, current: String, choices: List<String>, change: (String) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Choice(current, choices, change)
    }
}

@Composable
private fun LinkPicker(label: String, current: String?, choices: List<Feature>, change: (String?) -> Unit) {
    var menu by remember { mutableStateOf(false) }
    Column {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Box {
            OutlinedButton(onClick = { menu = true }) { Text(choices.firstOrNull { it.id == current }?.title ?: "None") }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text("None") }, onClick = { menu = false; change(null) })
                choices.forEach { item -> DropdownMenuItem(text = { Text("${item.title} · ${item.type}") }, onClick = { menu = false; change(item.id) }) }
            }
        }
    }
}

@Composable
fun CategoryManager(vm: LedgerViewModel, repo: Repo, categories: List<Category>, close: () -> Unit) {
    var input by rememberSaveable { mutableStateOf("") }
    var renaming by rememberSaveable { mutableStateOf<String?>(null) }
    var merging by rememberSaveable { mutableStateOf<String?>(null) }
    var deleting by rememberSaveable { mutableStateOf<String?>(null) }
    var target by rememberSaveable { mutableStateOf<String?>(null) }
    ModalBottomSheet(onDismissRequest = close, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), sheetMaxWidth = 640.dp) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 560.dp), contentPadding = PaddingValues(20.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item("top") {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Heading("Manage categories")
                    Text("Categories are shared by Simple and Hard features in this repository.")
                    Field(input, { input = it }, if (renaming != null) "Rename category" else "New category name", single = true, limit = 80)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Button(onClick = {
                            val selected = categories.find { it.id == renaming }
                            vm.action(after = { input = ""; renaming = null }) { if (selected == null) createCategory(repo.key, input) else rename(selected, input) }
                        }, enabled = input.isNotBlank()) { Text(if (renaming != null) "Save name" else "Create category") }
                        if (renaming != null) TextButton(onClick = { input = ""; renaming = null }) { Text("Cancel") }
                    }
                }
            }
            itemsIndexed(categories, key = { _, c -> c.id }) { index, c ->
                HorizontalDivider()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(c.name, modifier = Modifier.weight(1f))
                    Options("Options for ${c.name}", buildList {
                        add("Rename" to { renaming = c.id; input = c.name })
                        if (index > 0) add("Move up" to { vm.action { reorderCategories(categories, c.id, -1) }; Unit })
                        if (index < categories.lastIndex) add("Move down" to { vm.action { reorderCategories(categories, c.id, 1) }; Unit })
                        if (categories.size > 1) add("Merge into…" to { target = null; merging = c.id })
                        add("Delete category" to { deleting = c.id })
                    })
                }
            }
        }
    }
    categories.find { it.id == merging }?.let { source ->
        val options = categories.filter { it.id != source.id }
        AlertDialog(onDismissRequest = { merging = null }, title = { Text("Merge ${source.name}") },
            text = { Column { Text("Move all features to another category and remove this category."); Choice(options.find { it.id == target }?.name ?: "Select destination", options.map { it.name }, { name -> target = options.find { it.name == name }?.id }) } },
            confirmButton = { Button(onClick = { val destination = options.find { it.id == target }; if (destination != null) vm.action(after = { merging = null }) { merge(source, destination) } }, enabled = options.any { it.id == target }) { Text("Merge") } },
            dismissButton = { TextButton(onClick = { merging = null }) { Text("Cancel") } })
    }
    categories.find { it.id == deleting }?.let { source ->
        val default = categoryKey(source.name) == "uncategorized"
        val next = if (default) categories.firstOrNull { it.id != source.id } else null
        if (default && next == null) AlertDialog(onDismissRequest = { deleting = null }, title = { Text("Keep a fallback category") },
            text = { Text("Create another category before deleting Uncategorized.") }, confirmButton = { TextButton(onClick = { deleting = null }) { Text("OK") } })
        else Confirm("Delete ${source.name}?", "Existing features move to ${next?.name ?: "Uncategorized"}. No features are deleted.", "Delete category", { deleting = null }) {
            vm.action(after = { deleting = null }) { merge(source, next) }
        }
    }
}
