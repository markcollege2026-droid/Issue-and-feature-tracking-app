package io.github.markcollege2026droid.issuetracker.agenta.ui.repo

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Architecture
import androidx.compose.material.icons.filled.Archive
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Category
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.CategoryEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureDifficulty
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.FeatureStatus
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.Priority

@Composable
fun FeaturesTab(
    uiState: RepoDetailUiState,
    viewModel: RepositoryDetailViewModel
) {
    var selectedDifficulty by rememberSaveable { mutableStateOf(FeatureDifficulty.SIMPLE) }
    var search by rememberSaveable { mutableStateOf("") }
    var showArchived by rememberSaveable { mutableStateOf(false) }
    var statusFilter by rememberSaveable { mutableStateOf<FeatureStatus?>(null) }

    val collapsedCategories = remember { mutableStateMapOf<String, Boolean>() }
    var selectedIds by remember { mutableStateOf<Set<String>>(emptySet()) }

    var showCreateFeatureDialog by rememberSaveable { mutableStateOf(false) }
    var preselectedCategoryId by rememberSaveable { mutableStateOf<String?>(null) }
    var editingFeature by remember { mutableStateOf<FeatureEntity?>(null) }
    var featureIdsToDelete by remember { mutableStateOf<List<String>?>(null) }
    var showCategoryManager by rememberSaveable { mutableStateOf(false) }

    val filteredFeatures = remember(uiState.features, selectedDifficulty, search, showArchived, statusFilter) {
        val q = search.trim().lowercase()
        uiState.features.filter { f ->
            f.difficulty == selectedDifficulty &&
                f.isArchived == showArchived &&
                (statusFilter == null || f.status == statusFilter) &&
                (q.isEmpty() || f.title.lowercase().contains(q) || f.notes.lowercase().contains(q))
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        Column(modifier = Modifier.fillMaxSize()) {
            // Simple vs Hard Segmented Control (with distinct icons + labels)
            SingleChoiceSegmentedButtonRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
                FeatureDifficulty.entries.forEachIndexed { idx, diff ->
                    SegmentedButton(
                        selected = selectedDifficulty == diff,
                        onClick = { selectedDifficulty = diff },
                        shape = SegmentedButtonDefaults.itemShape(idx, FeatureDifficulty.entries.size),
                        icon = {
                            Icon(
                                imageVector = if (diff == FeatureDifficulty.SIMPLE) Icons.Default.Bolt else Icons.Default.Architecture,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    ) {
                        Text("${diff.label} Features")
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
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
            }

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
                    selected = statusFilter == null,
                    onClick = { statusFilter = null },
                    label = { Text("All Statuses") }
                )
                FeatureStatus.entries.forEach { st ->
                    FilterChip(
                        selected = statusFilter == st,
                        onClick = { statusFilter = if (statusFilter == st) null else st },
                        label = { Text(st.label) }
                    )
                }
            }

            if (selectedIds.isNotEmpty()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text("${selectedIds.size} selected", style = MaterialTheme.typography.labelLarge)
                    TextButton(onClick = {
                        viewModel.setFeaturesArchived(selectedIds.toList(), !showArchived)
                        selectedIds = emptySet()
                    }) { Text(if (showArchived) "Unarchive" else "Archive") }
                    TextButton(onClick = {
                        featureIdsToDelete = selectedIds.toList()
                    }) { Text("Delete") }
                    TextButton(onClick = { selectedIds = emptySet() }) { Text("Clear") }
                }
            }

            if (uiState.categories.isEmpty()) {
                Box(
                    modifier = Modifier.fillMaxSize().padding(32.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("No categories yet.", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "Create a category (e.g. 'Timers') to organize Simple and Hard features.",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Button(onClick = { showCategoryManager = true }) {
                            Text("Create Category")
                        }
                    }
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 88.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    uiState.categories.forEach { category ->
                        val catFeatures = filteredFeatures.filter { it.categoryId == category.id }
                        val isCollapsed = collapsedCategories[category.id] == true

                        item(key = "cat_${category.id}") {
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clickable { collapsedCategories[category.id] = !isCollapsed }
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            imageVector = if (isCollapsed) Icons.Default.ExpandMore else Icons.Default.ExpandLess,
                                            contentDescription = null
                                        )
                                        Spacer(Modifier.padding(4.dp))
                                        Text(
                                            text = "${category.name} (${catFeatures.size})",
                                            style = MaterialTheme.typography.titleSmall
                                        )
                                    }
                                    TextButton(onClick = {
                                        preselectedCategoryId = category.id
                                        showCreateFeatureDialog = true
                                    }) {
                                        Icon(Icons.Default.Add, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Text("Add Feature")
                                    }
                                }
                            }
                        }

                        if (!isCollapsed) {
                            items(catFeatures, key = { it.id }) { feature ->
                                FeatureCard(
                                    feature = feature,
                                    isSelected = feature.id in selectedIds,
                                    onToggleSelect = { checked ->
                                        selectedIds = if (checked) selectedIds + feature.id else selectedIds - feature.id
                                    },
                                    onEdit = { editingFeature = feature },
                                    onDuplicate = { viewModel.duplicateFeature(feature) },
                                    onArchive = { viewModel.setFeaturesArchived(listOf(feature.id), !feature.isArchived) },
                                    onDelete = { featureIdsToDelete = listOf(feature.id) }
                                )
                            }
                        }
                    }
                }
            }
        }

        FloatingActionButton(
            onClick = {
                preselectedCategoryId = uiState.categories.firstOrNull()?.id
                showCreateFeatureDialog = true
            },
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(16.dp)
        ) {
            Icon(Icons.Default.Add, contentDescription = "Add feature")
        }
    }

    if (showCreateFeatureDialog) {
        FeatureEditorDialog(
            initial = null,
            defaultDifficulty = selectedDifficulty,
            defaultCategoryId = preselectedCategoryId,
            categories = uiState.categories,
            onCreateInlineCategory = { name, onCreated ->
                viewModel.createCategory(name, selectedDifficulty, onCreated)
            },
            onDismiss = { showCreateFeatureDialog = false },
            onSave = { draft ->
                viewModel.createQuickFeature(
                    title = draft.title,
                    categoryId = draft.categoryId,
                    difficulty = draft.difficulty,
                    status = draft.status,
                    priority = draft.priority,
                    description = draft.description,
                    notes = draft.notes,
                    estimatedEffort = draft.estimatedEffort,
                    targetVersion = draft.targetVersion,
                    linkedIssueOrPr = draft.linkedIssueOrPr,
                    acceptanceCriteria = draft.acceptanceCriteria,
                    problemOrGoal = draft.problemOrGoal,
                    proposedApproach = draft.proposedApproach,
                    affectedAreas = draft.affectedAreas,
                    dependencies = draft.dependencies
                )
                showCreateFeatureDialog = false
            }
        )
    }

    editingFeature?.let { existing ->
        FeatureEditorDialog(
            initial = existing,
            defaultDifficulty = existing.difficulty,
            defaultCategoryId = existing.categoryId,
            categories = uiState.categories,
            onCreateInlineCategory = { name, onCreated ->
                viewModel.createCategory(name, existing.difficulty, onCreated)
            },
            onDismiss = { editingFeature = null },
            onSave = { draft ->
                viewModel.saveFeature(
                    existing.copy(
                        title = draft.title,
                        categoryId = draft.categoryId,
                        difficulty = draft.difficulty,
                        status = draft.status,
                        priority = draft.priority,
                        description = draft.description,
                        notes = draft.notes,
                        estimatedEffort = draft.estimatedEffort,
                        targetVersion = draft.targetVersion,
                        linkedIssueOrPr = draft.linkedIssueOrPr,
                        acceptanceCriteria = draft.acceptanceCriteria,
                        problemOrGoal = draft.problemOrGoal,
                        proposedApproach = draft.proposedApproach,
                        affectedAreas = draft.affectedAreas,
                        dependencies = draft.dependencies
                    )
                )
                editingFeature = null
            }
        )
    }

    featureIdsToDelete?.let { ids ->
        AlertDialog(
            onDismissRequest = { featureIdsToDelete = null },
            title = { Text("Delete ${ids.size} Feature(s)?") },
            text = { Text("This permanently deletes the selected feature(s) from local storage.") },
            confirmButton = {
                Button(onClick = {
                    viewModel.deleteFeatures(ids)
                    selectedIds = selectedIds - ids.toSet()
                    featureIdsToDelete = null
                }) { Text("Delete") }
            },
            dismissButton = {
                TextButton(onClick = { featureIdsToDelete = null }) { Text("Cancel") }
            }
        )
    }

    if (showCategoryManager) {
        CategoryManagerDialog(
            categories = uiState.categories,
            onCreate = { name -> viewModel.createCategory(name, selectedDifficulty) },
            onRename = { cat, newName -> viewModel.renameCategory(cat, newName) },
            onMerge = { src, dst -> viewModel.mergeCategories(src, dst) },
            onDelete = { catId, reassignId -> viewModel.deleteCategorySafely(catId, reassignId) },
            onDismiss = { showCategoryManager = false }
        )
    }
}

@Composable
private fun FeatureCard(
    feature: FeatureEntity,
    isSelected: Boolean,
    onToggleSelect: (Boolean) -> Unit,
    onEdit: () -> Unit,
    onDuplicate: () -> Unit,
    onArchive: () -> Unit,
    onDelete: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(checked = isSelected, onCheckedChange = onToggleSelect)
                Icon(
                    imageVector = if (feature.difficulty == FeatureDifficulty.SIMPLE) Icons.Default.Bolt else Icons.Default.Architecture,
                    contentDescription = feature.difficulty.label,
                    modifier = Modifier.size(18.dp),
                    tint = MaterialTheme.colorScheme.primary
                )
                Spacer(Modifier.padding(4.dp))
                Text(
                    text = feature.title,
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.weight(1f)
                )
            }

            Row(
                modifier = Modifier.horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                AssistChip(onClick = {}, label = { Text(feature.difficulty.label) })
                AssistChip(onClick = {}, label = { Text(feature.status.label) })
                AssistChip(onClick = {}, label = { Text("Priority: ${feature.priority.label}") })
                if (feature.estimatedEffort.isNotBlank()) {
                    AssistChip(onClick = {}, label = { Text("Effort: ${feature.estimatedEffort}") })
                }
            }

            if (feature.notes.isNotBlank()) {
                Text(feature.notes, style = MaterialTheme.typography.bodySmall)
            }
            if (feature.difficulty == FeatureDifficulty.HARD && feature.problemOrGoal.isNotBlank()) {
                Text("Goal: ${feature.problemOrGoal}", style = MaterialTheme.typography.bodySmall)
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                IconButton(onClick = onDuplicate) { Icon(Icons.Default.ContentCopy, contentDescription = "Duplicate") }
                IconButton(onClick = onArchive) { Icon(Icons.Default.Archive, contentDescription = "Archive") }
                IconButton(onClick = onEdit) { Icon(Icons.Default.Edit, contentDescription = "Edit") }
                IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, contentDescription = "Delete") }
            }
        }
    }
}

private data class FeatureDraft(
    val title: String,
    val categoryId: String,
    val difficulty: FeatureDifficulty,
    val status: FeatureStatus,
    val priority: Priority,
    val description: String,
    val notes: String,
    val estimatedEffort: String,
    val targetVersion: String,
    val linkedIssueOrPr: String,
    val acceptanceCriteria: String,
    val problemOrGoal: String,
    val proposedApproach: String,
    val affectedAreas: String,
    val dependencies: String
)

@Composable
private fun FeatureEditorDialog(
    initial: FeatureEntity?,
    defaultDifficulty: FeatureDifficulty,
    defaultCategoryId: String?,
    categories: List<CategoryEntity>,
    onCreateInlineCategory: (String, (CategoryEntity) -> Unit) -> Unit,
    onDismiss: () -> Unit,
    onSave: (FeatureDraft) -> Unit
) {
    var title by rememberSaveable { mutableStateOf(initial?.title.orEmpty()) }
    var difficulty by rememberSaveable { mutableStateOf(initial?.difficulty ?: defaultDifficulty) }
    var categoryId by rememberSaveable { mutableStateOf(initial?.categoryId ?: defaultCategoryId ?: categories.firstOrNull()?.id.orEmpty()) }
    var status by rememberSaveable { mutableStateOf(initial?.status ?: FeatureStatus.IDEA) }
    var priority by rememberSaveable { mutableStateOf(initial?.priority ?: Priority.MEDIUM) }
    var description by rememberSaveable { mutableStateOf(initial?.description.orEmpty()) }
    var notes by rememberSaveable { mutableStateOf(initial?.notes.orEmpty()) }
    var effort by rememberSaveable { mutableStateOf(initial?.estimatedEffort.orEmpty()) }
    var targetVersion by rememberSaveable { mutableStateOf(initial?.targetVersion.orEmpty()) }
    var linkedRef by rememberSaveable { mutableStateOf(initial?.linkedIssueOrPr.orEmpty()) }
    var acceptance by rememberSaveable { mutableStateOf(initial?.acceptanceCriteria.orEmpty()) }
    var problemOrGoal by rememberSaveable { mutableStateOf(initial?.problemOrGoal.orEmpty()) }
    var proposedApproach by rememberSaveable { mutableStateOf(initial?.proposedApproach.orEmpty()) }
    var affectedAreas by rememberSaveable { mutableStateOf(initial?.affectedAreas.orEmpty()) }
    var dependencies by rememberSaveable { mutableStateOf(initial?.dependencies.orEmpty()) }
    var inlineCatName by rememberSaveable { mutableStateOf("") }
    var validationError by rememberSaveable { mutableStateOf<String?>(null) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "New ${difficulty.label} Feature" else "Edit Feature") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (validationError != null) {
                    Text(validationError!!, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                }

                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it; validationError = null },
                    label = { Text("Title *") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )

                Text("Difficulty", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FeatureDifficulty.entries.forEach { d ->
                        FilterChip(selected = difficulty == d, onClick = { difficulty = d }, label = { Text(d.label) })
                    }
                }

                Text("Category *", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    categories.forEach { cat ->
                        FilterChip(
                            selected = categoryId == cat.id,
                            onClick = { categoryId = cat.id; validationError = null },
                            label = { Text(cat.name) }
                        )
                    }
                }

                // Inline category creation
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = inlineCatName,
                        onValueChange = { inlineCatName = it },
                        label = { Text("New category") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(
                        onClick = {
                            if (inlineCatName.isNotBlank()) {
                                onCreateInlineCategory(inlineCatName) { created ->
                                    categoryId = created.id
                                    inlineCatName = ""
                                }
                            }
                        }
                    ) { Text("Add") }
                }

                Text("Status", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    FeatureStatus.entries.forEach { st ->
                        FilterChip(selected = status == st, onClick = { status = st }, label = { Text(st.label) })
                    }
                }

                Text("Priority", style = MaterialTheme.typography.labelMedium)
                Row(
                    modifier = Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Priority.entries.forEach { p ->
                        FilterChip(selected = priority == p, onClick = { priority = p }, label = { Text(p.label) })
                    }
                }

                OutlinedTextField(value = notes, onValueChange = { notes = it }, label = { Text("Notes") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = description, onValueChange = { description = it }, label = { Text("Description") }, modifier = Modifier.fillMaxWidth())

                if (difficulty == FeatureDifficulty.HARD) {
                    OutlinedTextField(value = problemOrGoal, onValueChange = { problemOrGoal = it }, label = { Text("Problem or Goal") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = proposedApproach, onValueChange = { proposedApproach = it }, label = { Text("Proposed Approach") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = affectedAreas, onValueChange = { affectedAreas = it }, label = { Text("Affected Application Areas") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = dependencies, onValueChange = { dependencies = it }, label = { Text("Dependencies") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = acceptance, onValueChange = { acceptance = it }, label = { Text("Acceptance Criteria") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = effort, onValueChange = { effort = it }, label = { Text("Estimated Effort") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = targetVersion, onValueChange = { targetVersion = it }, label = { Text("Target Version") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(value = linkedRef, onValueChange = { linkedRef = it }, label = { Text("Linked GitHub Issue/PR") }, modifier = Modifier.fillMaxWidth())
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                when {
                    title.isBlank() -> validationError = "Title is required."
                    categoryId.isBlank() -> validationError = "Select or create a category."
                    else -> onSave(
                        FeatureDraft(
                            title, categoryId, difficulty, status, priority, description, notes,
                            effort, targetVersion, linkedRef, acceptance, problemOrGoal,
                            proposedApproach, affectedAreas, dependencies
                        )
                    )
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun CategoryManagerDialog(
    categories: List<CategoryEntity>,
    onCreate: (String) -> Unit,
    onRename: (CategoryEntity, String) -> Unit,
    onMerge: (String, String) -> Unit,
    onDelete: (String, String?) -> Unit,
    onDismiss: () -> Unit
) {
    var newName by rememberSaveable { mutableStateOf("") }
    var renameTarget by remember { mutableStateOf<CategoryEntity?>(null) }
    var renameValue by rememberSaveable { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Manage Categories") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newName,
                        onValueChange = { newName = it },
                        label = { Text("New category name") },
                        singleLine = true,
                        modifier = Modifier.weight(1f)
                    )
                    Button(onClick = {
                        if (newName.isNotBlank()) {
                            onCreate(newName)
                            newName = ""
                        }
                    }) { Text("Add") }
                }

                categories.forEach { cat ->
                    Card(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(8.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(cat.name, modifier = Modifier.weight(1f))
                            Row {
                                IconButton(onClick = {
                                    renameTarget = cat
                                    renameValue = cat.name
                                }) { Icon(Icons.Default.Edit, contentDescription = "Rename") }
                                IconButton(onClick = {
                                    val fallback = categories.firstOrNull { it.id != cat.id }?.id
                                    onDelete(cat.id, fallback)
                                }) { Icon(Icons.Default.Delete, contentDescription = "Delete") }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Done") } }
    )

    renameTarget?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("Rename Category") },
            text = {
                OutlinedTextField(
                    value = renameValue,
                    onValueChange = { renameValue = it },
                    label = { Text("Category Name") },
                    singleLine = true
                )
            },
            confirmButton = {
                Button(onClick = {
                    if (renameValue.isNotBlank()) {
                        onRename(target, renameValue)
                        renameTarget = null
                    }
                }) { Text("Rename") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("Cancel") } }
        )
    }
}
