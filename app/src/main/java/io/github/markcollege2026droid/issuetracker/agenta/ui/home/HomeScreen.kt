package io.github.markcollege2026droid.issuetracker.agenta.ui.home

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
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Public
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Sort
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.RepositoryWithCounts
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.UserEntity
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun HomeScreen(
    activeUser: UserEntity?,
    uiState: HomeUiState,
    onRefresh: () -> Unit,
    onQueryChange: (String) -> Unit,
    onOwnerFilterChange: (String?) -> Unit,
    onLanguageFilterChange: (String?) -> Unit,
    onVisibilityFilterChange: (VisibilityFilter) -> Unit,
    onToggleTrackedOnly: () -> Unit,
    onSortChange: (RepoSortOption) -> Unit,
    onClearFilters: () -> Unit,
    onDismissError: () -> Unit,
    onOpenRepo: (Long) -> Unit,
    onOpenSettings: () -> Unit
) {
    var sortMenuExpanded by remember { mutableStateOf(false) }
    var ownerMenuExpanded by remember { mutableStateOf(false) }
    var langMenuExpanded by remember { mutableStateOf(false) }

    LaunchedEffect(activeUser?.githubId) {
        if (activeUser != null && uiState.allRepositories.isEmpty()) {
            onRefresh()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("Repositories", maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (activeUser != null) {
                            Text(
                                text = "@${activeUser.username} · Agent A",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                actions = {
                    IconButton(onClick = onRefresh) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh repositories")
                    }
                    Box {
                        IconButton(onClick = { sortMenuExpanded = true }) {
                            Icon(Icons.Default.Sort, contentDescription = "Sort repositories")
                        }
                        DropdownMenu(
                            expanded = sortMenuExpanded,
                            onDismissRequest = { sortMenuExpanded = false }
                        ) {
                            RepoSortOption.entries.forEach { option ->
                                DropdownMenuItem(
                                    text = { Text(option.label) },
                                    onClick = {
                                        onSortChange(option)
                                        sortMenuExpanded = false
                                    }
                                )
                            }
                        }
                    }
                    IconButton(onClick = onOpenSettings) {
                        Icon(Icons.Default.Settings, contentDescription = "Settings")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            if (uiState.isOffline) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Default.WifiOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Text(
                            text = "Offline mode — showing cached repositories. Local planning works normally.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }

            if (uiState.errorMessage != null && !uiState.isOffline) {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = uiState.errorMessage,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(onClick = onDismissError) {
                            Icon(Icons.Default.Close, contentDescription = "Dismiss error")
                        }
                    }
                }
            }

            OutlinedTextField(
                value = uiState.filter.query,
                onValueChange = onQueryChange,
                placeholder = { Text("Search repositories by name, owner, or description") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                trailingIcon = {
                    if (uiState.filter.query.isNotEmpty()) {
                        IconButton(onClick = { onQueryChange("") }) {
                            Icon(Icons.Default.Close, contentDescription = "Clear search")
                        }
                    }
                },
                singleLine = true,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            )

            // Filter Chips Row
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                VisibilityFilter.entries.forEach { vis ->
                    FilterChip(
                        selected = uiState.filter.visibilityFilter == vis,
                        onClick = { onVisibilityFilterChange(vis) },
                        label = { Text(vis.label) }
                    )
                }

                FilterChip(
                    selected = uiState.filter.onlyWithTrackedItems,
                    onClick = onToggleTrackedOnly,
                    label = { Text("Tracked Items") }
                )

                if (uiState.availableOwners.size > 1) {
                    Box {
                        FilterChip(
                            selected = uiState.filter.ownerFilter != null,
                            onClick = { ownerMenuExpanded = true },
                            label = { Text(uiState.filter.ownerFilter ?: "Owner") }
                        )
                        DropdownMenu(
                            expanded = ownerMenuExpanded,
                            onDismissRequest = { ownerMenuExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("All Owners") },
                                onClick = { onOwnerFilterChange(null); ownerMenuExpanded = false }
                            )
                            uiState.availableOwners.forEach { owner ->
                                DropdownMenuItem(
                                    text = { Text(owner) },
                                    onClick = { onOwnerFilterChange(owner); ownerMenuExpanded = false }
                                )
                            }
                        }
                    }
                }

                if (uiState.availableLanguages.isNotEmpty()) {
                    Box {
                        FilterChip(
                            selected = uiState.filter.languageFilter != null,
                            onClick = { langMenuExpanded = true },
                            label = { Text(uiState.filter.languageFilter ?: "Language") }
                        )
                        DropdownMenu(
                            expanded = langMenuExpanded,
                            onDismissRequest = { langMenuExpanded = false }
                        ) {
                            DropdownMenuItem(
                                text = { Text("All Languages") },
                                onClick = { onLanguageFilterChange(null); langMenuExpanded = false }
                            )
                            uiState.availableLanguages.forEach { lang ->
                                DropdownMenuItem(
                                    text = { Text(lang) },
                                    onClick = { onLanguageFilterChange(lang); langMenuExpanded = false }
                                )
                            }
                        }
                    }
                }
            }

            PullToRefreshBox(
                isRefreshing = uiState.isSyncing,
                onRefresh = onRefresh,
                modifier = Modifier.fillMaxSize()
            ) {
                if (uiState.filteredRepositories.isEmpty() && !uiState.isSyncing) {
                    Box(
                        modifier = Modifier.fillMaxSize().padding(32.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = if (uiState.allRepositories.isEmpty()) {
                                    "No repositories cached yet."
                                } else {
                                    "No repositories match your current filters."
                                },
                                style = MaterialTheme.typography.titleMedium
                            )
                            TextButton(
                                onClick = {
                                    if (uiState.allRepositories.isEmpty()) onRefresh() else onClearFilters()
                                }
                            ) {
                                Text(if (uiState.allRepositories.isEmpty()) "Sync Now" else "Clear Filters")
                            }
                        }
                    }
                } else {
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 340.dp),
                        contentPadding = PaddingValues(16.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                        modifier = Modifier.fillMaxSize()
                    ) {
                        items(
                            items = uiState.filteredRepositories,
                            key = { it.repository.githubRepoId }
                        ) { item ->
                            RepositoryCard(
                                item = item,
                                onClick = { onOpenRepo(item.repository.githubRepoId) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun RepositoryCard(
    item: RepositoryWithCounts,
    onClick: () -> Unit
) {
    val repo = item.repository
    val dateStr = remember(repo.updatedAt) {
        DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(repo.updatedAt))
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .clickable(onClick = onClick),
        elevation = CardDefaults.cardElevation(defaultElevation = 2.dp)
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = repo.name,
                        style = MaterialTheme.typography.titleMedium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = repo.owner,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                AssistChip(
                    onClick = onClick,
                    label = { Text(if (repo.isPrivate) "Private" else "Public") },
                    leadingIcon = {
                        Icon(
                            imageVector = if (repo.isPrivate) Icons.Default.Lock else Icons.Default.Public,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                )
            }

            if (!repo.description.isNullOrBlank()) {
                Text(
                    text = repo.description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (!repo.primaryLanguage.isNullOrBlank()) {
                    Text(
                        text = repo.primaryLanguage,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.primary
                    )
                }
                Text(
                    text = "Issues: ${repo.openIssuesCount}",
                    style = MaterialTheme.typography.labelMedium
                )
                Spacer(Modifier.weight(1f))
                Text(
                    text = "Updated $dateStr",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Spacer(Modifier.height(2.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                MetricBadge(Icons.Default.BugReport, "Heavy: ${item.heavyBugCount}")
                MetricBadge(Icons.Default.Lightbulb, "Features: ${item.featureCount}")
                MetricBadge(Icons.Default.DeleteSweep, "Remove: ${item.removalCount}")
            }
        }
    }
}

@Composable
private fun MetricBadge(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    text: String
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(15.dp), tint = MaterialTheme.colorScheme.secondary)
        Text(text, style = MaterialTheme.typography.labelSmall)
    }
}
