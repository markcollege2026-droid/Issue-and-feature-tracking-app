package io.github.markcollege2026droid.issuetracker.agenta.ui.repo

import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.BugReport
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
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
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun RepositoryDetailScreen(
    uiState: RepoDetailUiState,
    viewModel: RepositoryDetailViewModel,
    onBack: () -> Unit
) {
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    LaunchedEffect(uiState.message, uiState.errorMessage) {
        val text = uiState.errorMessage ?: uiState.message
        if (text != null) {
            snackbarHostState.showSnackbar(text)
            viewModel.clearMessages()
        }
    }

    val repo = uiState.repository
    val lastSyncedText = remember(repo?.lastSyncedAt) {
        val ts = repo?.lastSyncedAt ?: 0L
        if (ts == 0L) "Never synced"
        else "Synced ${DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT).format(Date(ts))}"
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isTablet = maxWidth >= 600.dp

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
                                    text = "${repo.owner} · $lastSyncedText",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    },
                    navigationIcon = {
                        IconButton(onClick = onBack) {
                            Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                        }
                    },
                    actions = {
                        if (repo != null) {
                            AssistChip(
                                onClick = { viewModel.syncIssues() },
                                label = { Text(repo.syncStatus.label) }
                            )
                            IconButton(onClick = { viewModel.syncIssues() }) {
                                Icon(Icons.Default.Sync, contentDescription = "Sync GitHub issues")
                            }
                            IconButton(
                                onClick = {
                                    val intent = Intent(Intent.ACTION_VIEW, Uri.parse(repo.htmlUrl))
                                    context.startActivity(intent)
                                }
                            ) {
                                Icon(Icons.Default.OpenInBrowser, contentDescription = "Open on GitHub")
                            }
                        }
                    }
                )
            },
            bottomBar = {
                if (!isTablet) {
                    NavigationBar {
                        RepoSection.entries.forEach { section ->
                            NavigationBarItem(
                                selected = uiState.selectedSection == section,
                                onClick = { viewModel.selectSection(section) },
                                icon = { SectionIcon(section) },
                                label = { Text(section.label, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                            )
                        }
                    }
                }
            }
        ) { padding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(padding)
            ) {
                if (isTablet) {
                    NavigationRail(modifier = Modifier.fillMaxHeight()) {
                        RepoSection.entries.forEach { section ->
                            NavigationRailItem(
                                selected = uiState.selectedSection == section,
                                onClick = { viewModel.selectSection(section) },
                                icon = { SectionIcon(section) },
                                label = { Text(section.label) }
                            )
                        }
                    }
                }

                Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                    if (uiState.isSyncing) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    if (!repo?.description.isNullOrBlank()) {
                        Text(
                            text = repo!!.description!!,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                    }

                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        when (uiState.selectedSection) {
                            RepoSection.HEAVY_BUGS -> HeavyBugsTab(uiState = uiState, viewModel = viewModel)
                            RepoSection.FEATURES -> FeaturesTab(uiState = uiState, viewModel = viewModel)
                            RepoSection.REMOVALS -> RemovalsTab(uiState = uiState, viewModel = viewModel)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionIcon(section: RepoSection) {
    when (section) {
        RepoSection.HEAVY_BUGS -> Icon(Icons.Default.BugReport, contentDescription = null)
        RepoSection.FEATURES -> Icon(Icons.Default.Lightbulb, contentDescription = null)
        RepoSection.REMOVALS -> Icon(Icons.Default.DeleteSweep, contentDescription = null)
    }
}
