package io.github.markcollege2026droid.issuetracker.agentb.ui.repo.features

import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.MergeType
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.CategoryEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.FeatureEntity
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.FeatureDifficulty
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.FeatureStatus
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.Priority
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.BadgePill
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.DifficultyBadge
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.PriorityBadge
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.SyncStateBadge

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FeaturesSection(
    categories: List<CategoryEntity>,
    features: List<FeatureEntity>,
    draft: FeatureEntity?,
    onDraftChanged: (FeatureEntity?) -> Unit,
    onNewFeatureInCategory: (String, FeatureDifficulty) -> Unit,
    onSaveFeature: (FeatureEntity) -> Unit,
    onDuplicateFeature: (String) -> Unit,
    onToggleArchiveFeature: (String) -> Unit,
    onDeleteFeature: (String) -> Unit,
    onBulkStatus: (List<String>, FeatureStatus) -> Unit,
    onBulkArchive: (List<String>, Boolean) -> Unit,
    onCreateCategory: (String, (CategoryEntity) -> Unit) -> Unit,
    onRenameCategory: (String, String) -> Unit,
    onMergeCategories: (String, String) -> Unit,
    onDeleteCategorySafely: (String, String?) -> Unit,
    onMoveCategoryOrder: (String, Boolean) -> Unit
) {
    var search by remember { mutableStateOf("") }
    var difficultyFilter by remember { mutableStateOf<FeatureDifficulty?>(null) }
    var statusFilter by remember { mutableStateOf<FeatureStatus?>(null) }
    var showArchived by remember { mutableStateOf(false) }
    var bulkMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(setOf<String>()) }
    var showCategoryManager by remember { mutableStateOf(false) }
    var confirmDeleteFeatureId by remember { mutableStateOf<String?>(null) }
    val collapsedMap = remember { mutableStateMapOf<String, Boolean>() }

    val filteredFeatures = remember(features, search, difficultyFilter, statusFilter, showArchived) {
        val q = search.trim().lowercase()
        features.filter { f ->
            f.isArchived == showArchived &&
                (difficultyFilter == null || f.difficulty == difficultyFilter) &&
                (statusFilter == null || f.status == statusFilter) &&
                (q.isEmpty() || f.title.lowercase().contains(q) || f.description.lowercase().contains(q) || f.notes.lowercase().contains(q))
        }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = search,
                onValueChange = { search = it },
                placeholder = { Text("Search features...") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                singleLine = true,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = { showCategoryManager = true }) {
                Icon(Icons.Default.Category, contentDescription = "Manage categories")
            }
            IconButton(onClick = {
                bulkMode = !bulkMode
                if (!bulkMode) selectedIds = emptySet()
            }) {
                Icon(Icons.Default.SelectAll, contentDescription = "Bulk actions")
            }
        }

        FlowRow(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = difficultyFilter == null,
                onClick = { difficultyFilter = null },
                label = { Text("All") }
            )
            FilterChip(
                selected = difficultyFilter == FeatureDifficulty.SIMPLE,
                onClick = { difficultyFilter = FeatureDifficulty.SIMPLE },
                label = { Text("Simple") }
            )
            FilterChip(
                selected = difficultyFilter == FeatureDifficulty.HARD,
                onClick = { difficultyFilter = FeatureDifficulty.HARD },
                label = { Text("Hard") }
            )
            FilterChip(
                selected = showArchived,
                onClick = { showArchived = !showArchived },
                label = { Text(if (showArchived) "Archived" else "Active") }
            )
            FeatureStatus.entries.take(4).forEach { st ->
                FilterChip(
                    selected = statusFilter == st,
                    onClick = { statusFilter = if (statusFilter == st) null else st },
                    label = { Text(st.label) }
                )
            }
        }

        if (bulkMode && selectedIds.isNotEmpty()) {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)
            ) {
                Row(
                    modifier = Modifier.padding(10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("${selectedIds.size} selected", style = MaterialTheme.typography.labelLarge)
                    TextButton(onClick = {
                        onBulkStatus(selectedIds.toList(), FeatureStatus.PLANNED)
                        selectedIds = emptySet()
                        bulkMode = false
                    }) { Text("Plan") }
                    TextButton(onClick = {
                        onBulkStatus(selectedIds.toList(), FeatureStatus.DONE)
                        selectedIds = emptySet()
                        bulkMode = false
                    }) { Text("Done") }
                    TextButton(onClick = {
                        onBulkArchive(selectedIds.toList(), !showArchived)
                        selectedIds = emptySet()
                        bulkMode = false
                    }) { Text(if (showArchived) "Unarchive" else "Archive") }
                }
            }
        }

        if (categories.isEmpty()) {
            Column(
                modifier = Modifier.fillMaxSize().padding(32.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text("No categories yet", style = MaterialTheme.typography.titleMedium)
                Text(
                    text = "Create a category (e.g. Timers, UI, Sync) to organize Simple and Hard features.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.padding(6.dp))
                Button(onClick = { showCategoryManager = true }) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(Modifier.width(4.dp))
                    Text("Create Category")
                }
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(categories, key = { it.id }) { category ->
                    val catFeatures = filteredFeatures.filter { it.categoryId == category.id }
                    val isCollapsed = collapsedMap[category.id] ?: false

                    Card(modifier = Modifier.fillMaxWidth()) {
                        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { collapsedMap[category.id] = !isCollapsed },
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = if (isCollapsed) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                                    contentDescription = if (isCollapsed) "Expand" else "Collapse"
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    text = "${category.name} (${catFeatures.size})",
                                    style = MaterialTheme.typography.titleMedium,
                                    modifier = Modifier.weight(1f)
                                )
                                TextButton(onClick = {
                                    onNewFeatureInCategory(category.id, difficultyFilter ?: FeatureDifficulty.SIMPLE)
                                }) {
                                    Icon(Icons.Default.Add, contentDescription = null)
                                    Text("Add")
                                }
                            }

                            if (!isCollapsed) {
                                if (catFeatures.isEmpty()) {
                                    Text(
                                        text = "No features in this category yet.",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(start = 8.dp, bottom = 4.dp)
                                    )
                                } else {
                                    catFeatures.forEach { feature ->
                                        HorizontalDivider()
                                        FeatureRow(
                                            feature = feature,
                                            bulkMode = bulkMode,
                                            selected = selectedIds.contains(feature.id),
                                            onToggleSelect = {
                                                selectedIds = if (selectedIds.contains(feature.id)) {
                                                    selectedIds - feature.id
                                                } else {
                                                    selectedIds + feature.id
                                                }
                                            },
                                            onEdit = { onDraftChanged(feature) },
                                            onDuplicate = { onDuplicateFeature(feature.id) },
                                            onArchive = { onToggleArchiveFeature(feature.id) },
                                            onDelete = { confirmDeleteFeatureId = feature.id }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (draft != null) {
        FeatureEditorDialog(
            feature = draft,
            categories = categories,
            onUpdateDraft = onDraftChanged,
            onCreateCategoryInline = onCreateCategory,
            onDismiss = { onDraftChanged(null) },
            onSave = onSaveFeature
        )
    }

    if (showCategoryManager) {
        CategoryManagerDialog(
            categories = categories,
            features = features,
            onCreate = { name -> onCreateCategory(name) {} },
            onRename = onRenameCategory,
            onMerge = onMergeCategories,
            onDeleteSafely = onDeleteCategorySafely,
            onMoveOrder = onMoveCategoryOrder,
            onDismiss = { showCategoryManager = false }
        )
    }

    if (confirmDeleteFeatureId != null) {
        AlertDialog(
            onDismissRequest = { confirmDeleteFeatureId = null },
            title = { Text("Delete Feature?") },
            text = { Text("This permanently removes this feature from local storage.") },
            confirmButton = {
                Button(onClick = {
                    onDeleteFeature(confirmDeleteFeatureId!!)
                    confirmDeleteFeatureId = null
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteFeatureId = null }) { Text("Cancel") }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeatureRow(
    feature: FeatureEntity,
    bulkMode: Boolean,
    selected: Boolean,
    onToggleSelect: () -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (bulkMode) {
                Checkbox(checked = selected, onCheckedChange = { onToggleSelect() })
            }
            Text(
                text = feature.title,
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.weight(1f)
            )
            IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, contentDescription = "Edit") }
            IconButton(onClick = onDuplicate) { Icon(Icons.Default.ContentCopy, contentDescription = "Duplicate") }
            IconButton(onClick = onArchive) { Icon(Icons.Default.Archive, contentDescription = "Archive") }
            IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, contentDescription = "Delete") }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            DifficultyBadge(feature.difficulty)
            PriorityBadge(feature.priority)
            BadgePill(
                text = feature.status.label,
                icon = null,
                containerColor = MaterialTheme.colorScheme.surfaceVariant,
                contentColor = MaterialTheme.colorScheme.onSurfaceVariant
            )
            SyncStateBadge(feature.syncState)
        }
        if (feature.notes.isNotBlank()) {
            Text(feature.notes, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FeatureEditorDialog(
    feature: FeatureEntity,
    categories: List<CategoryEntity>,
    onUpdateDraft: (FeatureEntity) -> Unit,
    onCreateCategoryInline: (String, (CategoryEntity) -> Unit) -> Unit,
    onDismiss: () -> Unit,
    onSave: (FeatureEntity) -> Unit
) {
    var titleError by remember { mutableStateOf<String?>(null) }
    var categoryError by remember { mutableStateOf<String?>(null) }
    var newCategoryName by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (feature.title.isBlank()) "New Feature" else "Edit Feature") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = feature.title,
                    onValueChange = {
                        titleError = null
                        onUpdateDraft(feature.copy(title = it))
                    },
                    label = { Text("Title *") },
                    isError = titleError != null,
                    supportingText = titleError?.let { err -> { Text(err) } },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text("Difficulty", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FeatureDifficulty.entries.forEach { diff ->
                        FilterChip(
                            selected = feature.difficulty == diff,
                            onClick = { onUpdateDraft(feature.copy(difficulty = diff)) },
                            label = { Text(diff.label) }
                        )
                    }
                }

                Text("Category *", style = MaterialTheme.typography.labelMedium)
                if (categoryError != null) {
                    Text(categoryError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.labelSmall)
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    categories.forEach { cat ->
                        FilterChip(
                            selected = feature.categoryId == cat.id,
                            onClick = {
                                categoryError = null
                                onUpdateDraft(feature.copy(categoryId = cat.id))
                            },
                            label = { Text(cat.name) }
                        )
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = newCategoryName,
                        onValueChange = { newCategoryName = it },
                        label = { Text("Inline new category") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = {
                        if (newCategoryName.isNotBlank()) {
                            val name = newCategoryName.trim()
                            newCategoryName = ""
                            onCreateCategoryInline(name) { created ->
                                categoryError = null
                                onUpdateDraft(feature.copy(categoryId = created.id))
                            }
                        }
                    }) { Text("Add") }
                }

                Text("Status", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FeatureStatus.entries.forEach { st ->
                        FilterChip(
                            selected = feature.status == st,
                            onClick = { onUpdateDraft(feature.copy(status = st)) },
                            label = { Text(st.label) }
                        )
                    }
                }

                Text("Priority", style = MaterialTheme.typography.labelMedium)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Priority.entries.forEach { pr ->
                        FilterChip(
                            selected = feature.priority == pr,
                            onClick = { onUpdateDraft(feature.copy(priority = pr)) },
                            label = { Text(pr.label) }
                        )
                    }
                }

                OutlinedTextField(
                    value = feature.notes,
                    onValueChange = { onUpdateDraft(feature.copy(notes = it)) },
                    label = { Text("Notes") },
                    minLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )

                if (feature.difficulty == FeatureDifficulty.HARD) {
                    OutlinedTextField(
                        value = feature.problemOrGoal,
                        onValueChange = { onUpdateDraft(feature.copy(problemOrGoal = it)) },
                        label = { Text("Problem or Goal") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = feature.proposedApproach,
                        onValueChange = { onUpdateDraft(feature.copy(proposedApproach = it)) },
                        label = { Text("Proposed Approach") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = feature.affectedAreas,
                        onValueChange = { onUpdateDraft(feature.copy(affectedAreas = it)) },
                        label = { Text("Affected Application Areas") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = feature.dependencies,
                        onValueChange = { onUpdateDraft(feature.copy(dependencies = it)) },
                        label = { Text("Dependencies") },
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = feature.acceptanceCriteria,
                        onValueChange = { onUpdateDraft(feature.copy(acceptanceCriteria = it)) },
                        label = { Text("Acceptance Criteria") },
                        minLines = 2,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = feature.estimatedEffort,
                        onValueChange = { onUpdateDraft(feature.copy(estimatedEffort = it)) },
                        label = { Text("Estimated Effort") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = feature.targetVersion,
                        onValueChange = { onUpdateDraft(feature.copy(targetVersion = it)) },
                        label = { Text("Target Version") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = feature.linkedIssueOrPr,
                        onValueChange = { onUpdateDraft(feature.copy(linkedIssueOrPr = it)) },
                        label = { Text("Linked GitHub Issue/PR") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                var valid = true
                if (feature.title.isBlank()) {
                    titleError = "Title is required"
                    valid = false
                }
                if (feature.categoryId.isBlank()) {
                    categoryError = "Select or create a category"
                    valid = false
                }
                if (valid) onSave(feature)
            }) { Text("Save") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        }
    )
}

@Composable
private fun CategoryManagerDialog(
    categories: List<CategoryEntity>,
    features: List<FeatureEntity>,
    onCreate: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onMerge: (String, String) -> Unit,
    onDeleteSafely: (String, String?) -> Unit,
    onMoveOrder: (String, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var newName by remember { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<CategoryEntity?>(null) }
    var renameText by remember { mutableStateOf("") }
    var mergeSource by remember { mutableStateOf<CategoryEntity?>(null) }
    var deleteSource by remember { mutableStateOf<CategoryEntity?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Manage Categories") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        label = { Text("New category") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(onClick = {
                        if (newName.isNotBlank()) {
                            onCreate(newName.trim())
                            newName = ""
                        }
                    }) { Text("Add") }
                }
                HorizontalDivider()
                categories.forEach { cat ->
                    val count = features.count { it.categoryId == cat.id }
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                        Text("${cat.name} ($count)", modifier = Modifier.weight(1f))
                        IconButton(onClick = { onMoveOrder(cat.id, true) }) {
                            Icon(Icons.Default.ArrowUpward, contentDescription = "Move up")
                        }
                        IconButton(onClick = { onMoveOrder(cat.id, false) }) {
                            Icon(Icons.Default.ArrowDownward, contentDescription = "Move down")
                        }
                        IconButton(onClick = {
                            renameTarget = cat
                            renameText = cat.name
                        }) {
                            Icon(Icons.Default.Edit, contentDescription = "Rename")
                        }
                        if (categories.size > 1) {
                            IconButton(onClick = { mergeSource = cat }) {
                                Icon(Icons.Default.MergeType, contentDescription = "Merge")
                            }
                        }
                        IconButton(onClick = { deleteSource = cat }) {
                            Icon(Icons.Default.Delete, contentDescription = "Delete")
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Done") }
        }
    )

    if (renameTarget != null) {
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename Category") },
            text = {
                OutlinedTextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    label = { Text("Category name") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    if (renameText.isNotBlank()) {
                        onRename(renameTarget!!.id, renameText.trim())
                        renameTarget = null
                    }
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Cancel") } }
        )
    }

    if (mergeSource != null) {
        val targets = categories.filter { it.id != mergeSource!!.id }
        AlertDialog(
            onDismissRequest = { mergeSource = null },
            title = { Text("Merge '${mergeSource!!.name}' into...") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    targets.forEach { target ->
                        OutlinedButton(
                            onClick = {
                                onMerge(mergeSource!!.id, target.id)
                                mergeSource = null
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) { Text(target.name) }
                    }
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { mergeSource = null }) { Text("Cancel") } }
        )
    }

    if (deleteSource != null) {
        val cat = deleteSource!!
        val count = features.count { it.categoryId == cat.id }
        val others = categories.filter { it.id != cat.id }
        AlertDialog(
            onDismissRequest = { deleteSource = null },
            title = { Text("Delete '${cat.name}'?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (count == 0) {
                        Text("This category is empty and can be safely deleted.")
                    } else if (others.isEmpty()) {
                        Text("This category contains $count feature(s). Create another category first to move them before deleting.")
                    } else {
                        Text("This category has $count feature(s). Choose a category to move them to before deleting:")
                        others.forEach { target ->
                            OutlinedButton(
                                onClick = {
                                    onDeleteSafely(cat.id, target.id)
                                    deleteSource = null
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) { Text("Move to ${target.name} & Delete") }
                        }
                    }
                }
            },
            confirmButton = {
                if (count == 0) {
                    Button(onClick = {
                        onDeleteSafely(cat.id, null)
                        deleteSource = null
                    }) { Text("Delete") }
                }
            },
            dismissButton = { TextButton(onClick = { deleteSource = null }) { Text("Cancel") } }
        )
    }
}
