package io.github.markcollege2026droid.issuetracker.agenta.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Logout
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.markcollege2026droid.issuetracker.agenta.BuildConfig
import io.github.markcollege2026droid.issuetracker.agenta.ui.auth.AuthUiState

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(
    uiState: AuthUiState,
    onBack: () -> Unit,
    onSwitchAccount: (Long) -> Unit,
    onSignOut: () -> Unit,
    onUpdateOAuthClientId: (String) -> Unit,
    onUpdateAllowIssueCreation: (Boolean) -> Unit,
    onUpdateBackgroundSync: (Boolean) -> Unit
) {
    var clientId by rememberSaveable(uiState.settings.oauthClientId) {
        mutableStateOf(uiState.settings.oauthClientId)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("Settings") },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Active Account
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("GitHub Account", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = uiState.activeUser?.let { "Signed in as @${it.username}" } ?: "Not signed in",
                        style = MaterialTheme.typography.bodyMedium
                    )
                    if (uiState.allUsers.size > 1) {
                        Text("Switch Account", style = MaterialTheme.typography.labelLarge)
                        uiState.allUsers.forEach { user ->
                            if (user.githubId != uiState.activeUser?.githubId) {
                                OutlinedButton(
                                    onClick = { onSwitchAccount(user.githubId) },
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Text("Switch to @${user.username}")
                                }
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = onSignOut,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.AutoMirrored.Filled.Logout, contentDescription = null)
                        Text("  Sign Out (Local data preserved)")
                    }
                }
            }

            // Permissions & Sync
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    Text("GitHub Permissions & Sync", style = MaterialTheme.typography.titleMedium)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Allow GitHub Issue Creation", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "Explicitly opt in before creating GitHub issues from local Heavy Bugs.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = uiState.settings.allowGitHubIssueCreation,
                            onCheckedChange = onUpdateAllowIssueCreation
                        )
                    }

                    HorizontalDivider()

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Periodic Background Refresh", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "Use WorkManager to refresh repositories every 6 hours when online.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = uiState.settings.backgroundSyncEnabled,
                            onCheckedChange = onUpdateBackgroundSync
                        )
                    }
                }
            }

            // OAuth Client ID
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Text("OAuth Configuration", style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(
                        value = clientId,
                        onValueChange = { clientId = it },
                        label = { Text("GitHub OAuth Client ID") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    Button(onClick = { onUpdateOAuthClientId(clientId) }) {
                        Text("Save Client ID")
                    }
                }
            }

            // App Variant Info
            Card(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier.padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text("Application Variant", style = MaterialTheme.typography.titleMedium)
                    Text("Variant: agenta", style = MaterialTheme.typography.bodySmall)
                    Text("Application ID: ${BuildConfig.APPLICATION_ID}", style = MaterialTheme.typography.bodySmall)
                    Text("Version: ${BuildConfig.VERSION_NAME}", style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
