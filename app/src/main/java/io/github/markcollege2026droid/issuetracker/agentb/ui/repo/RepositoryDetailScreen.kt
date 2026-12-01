package io.github.markcollege2026droid.issuetracker.agentb.ui.repo

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.FeatureDifficulty
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.RepoSyncStatus
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.RepoSyncBadge
import io.github.markcollege2026droid.issuetracker.agentb.ui.components.formatTimestamp
import io.github.markcollege2026droid.issuetracker.agentb.ui.repo.features.FeaturesSection
import io.github.markcollege2026droid.issuetracker.agentb.ui.repo.heavybugs.HeavyBugsSection
import io.github.markcollege2026droid.issuetracker.agentb.ui.repo.removals.RemovalsSection

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RepositoryDetailScreen(
    viewModel: RepositoryViewModel,
    onNavigateBack: () -> Unit
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val section by viewModel.selectedSection.collectAsStateWithLifecycle()
    val featureDraft by viewModel.featureDraft.collectAsStateWithLifecycle()
    val removalDraft by viewModel.removalDraft.collectAsStateWithLifecycle()
    val bugDraft by viewModel.bugDraft.collectAsStateWithLifecycle()
    val snackbarHostState = remember { SnackbarHostState() }
    val context = LocalContext.current
    val isTablet = LocalConfiguration.current.screenWidthDp >= 600

    LaunchedEffect(state.snackbarMessage) {
        val msg = state.snackbarMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.clearSnackbar()
    }

    val repo = state.repository

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = repo?.name ?: "Repository",
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (repo != null) {
                            Text(
                                text = "${repo.owner} • Synced: ${formatTimestamp(repo.lastSyncedAt)}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                actions = {
                    if (repo != null) {
                        RepoSyncBadge(repo.syncStatus, modifier = Modifier.padding(end = 4.dp))
                        IconButton(onClick = {
                            context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(repo.htmlUrl)))
                        }) {
                            Icon(Icons.Default.OpenInBrowser, contentDescription = "Open on GitHub")
                        }
                    }
                    IconButton(onClick = viewModel::syncIssues, enabled = !state.isSyncing) {
                        Icon(Icons.Default.Sync, contentDescription = "Sync issues")
                    }
                }
            )
        },
        bottomBar = {
            if (!isTablet) {
                NavigationBar {
                    RepoSection.entries.forEach { item ->
                        NavigationBarItem(
                            selected = section == item,
                            onClick = { viewModel.selectSection(item) },
                            icon = { Icon(sectionIcon(item), contentDescription = item.label) },
                            label = { Text(item.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        )
                    }
                }
            }
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = {
                    when (section) {
                        RepoSection.HEAVY_BUGS -> viewModel.setBugDraft(viewModel.newDefaultHeavyBug())
                        RepoSection.FEATURES -> {
                            val defaultCatId = state.categories.firstOrNull()?.id.orEmpty()
                            viewModel.setFeatureDraft(viewModel.newDefaultFeature(defaultCatId, FeatureDifficulty.SIMPLE))
                        }
                        RepoSection.REMOVALS -> viewModel.setRemovalDraft(viewModel.newDefaultRemoval())
                    }
                }
            ) {
                Icon(Icons.Default.Add, contentDescription = "Add item")
            }
        }
    ) { padding ->
        Row(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (isTablet) {
                NavigationRail {
                    RepoSection.entries.forEach { item ->
                        NavigationRailItem(
                            selected = section == item,
                            onClick = { viewModel.selectSection(item) },
                            icon = { Icon(sectionIcon(item), contentDescription = item.label) },
                            label = { Text(item.label) }
                        )
                    }
                }
            }

            Column(modifier = Modifier.weight(1f).fillMaxSize()) {
                if (state.isSyncing || repo?.syncStatus == RepoSyncStatus.SYNCING) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                if (!repo?.description.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = repo?.description.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }

                when (section) {
                    RepoSection.HEAVY_BUGS -> HeavyBugsSection(
                        bugs = state.heavyBugs,
                        metrics = state.heavyBugMetrics,
                        issueCreationEnabled = state.issueCreationEnabled,
                        draft = bugDraft,
                        onDraftChanged = viewModel::setBugDraft,
                        onSaveBug = viewModel::saveHeavyBug,
                        onToggleHeavyBug = viewModel::toggleMarkAsHeavyBug,
                        onDeleteBug = viewModel::deleteHeavyBug,
                        onPublishToGitHub = viewModel::publishHeavyBugToGitHub
                    )
                    RepoSection.FEATURES -> FeaturesSection(
                        categories = state.categories,
                        features = state.features,
                        draft = featureDraft,
                        onDraftChanged = viewModel::setFeatureDraft,
                        onNewFeatureInCategory = { catId, diff ->
                            viewModel.setFeatureDraft(viewModel.newDefaultFeature(catId, diff))
                        },
                        onSaveFeature = viewModel::saveFeature,
                        onDuplicateFeature = viewModel::duplicateFeature,
                        onToggleArchiveFeature = viewModel::toggleArchiveFeature,
                        onDeleteFeature = viewModel::deleteFeature,
                        onBulkStatus = viewModel::bulkUpdateFeatureStatus,
                        onBulkArchive = viewModel::bulkArchiveFeatures,
                        onCreateCategory = { name, onCreated -> viewModel.createCategory(name, onCreated = onCreated) },
                        onRenameCategory = viewModel::renameCategory,
                        onMergeCategories = viewModel::mergeCategories,
                        onDeleteCategorySafely = viewModel::deleteCategorySafely,
                        onMoveCategoryOrder = viewModel::moveCategoryOrder
                    )
                    RepoSection.REMOVALS -> RemovalsSection(
                        items = state.removalItems,
                        draft = removalDraft,
                        onDraftChanged = viewModel::setRemovalDraft,
                        onSaveItem = viewModel::saveRemovalItem,
                        onToggleArchive = viewModel::toggleArchiveRemovalItem,
                        onDeleteItem = viewModel::deleteRemovalItem
                    )
                }
            }
        }
    }
}

private fun sectionIcon(section: RepoSection) = when (section) {
    RepoSection.HEAVY_BUGS -> Icons.Default.BugReport
    RepoSection.FEATURES -> Icons.Default.Star
    RepoSection.REMOVALS -> Icons.Default.DeleteSweep
}
