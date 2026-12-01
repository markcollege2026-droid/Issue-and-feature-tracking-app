package io.github.markcollege2026droid.issuetracker.agenta

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import dagger.hilt.android.AndroidEntryPoint
import io.github.markcollege2026droid.issuetracker.agenta.ui.auth.AuthScreen
import io.github.markcollege2026droid.issuetracker.agenta.ui.auth.AuthViewModel
import io.github.markcollege2026droid.issuetracker.agenta.ui.home.HomeScreen
import io.github.markcollege2026droid.issuetracker.agenta.ui.home.HomeViewModel
import io.github.markcollege2026droid.issuetracker.agenta.ui.repo.RepositoryDetailScreen
import io.github.markcollege2026droid.issuetracker.agenta.ui.repo.RepositoryDetailViewModel
import io.github.markcollege2026droid.issuetracker.agenta.ui.settings.SettingsScreen
import io.github.markcollege2026droid.issuetracker.agenta.ui.theme.IssueTrackerTheme
import androidx.hilt.navigation.compose.hiltViewModel

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    private val authViewModel: AuthViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        authViewModel.handleOAuthCallback(intent?.data)

        setContent {
            IssueTrackerTheme {
                val authState by authViewModel.uiState.collectAsStateWithLifecycle()
                val navController = rememberNavController()

                if (authState.activeUser == null) {
                    AuthScreen(
                        uiState = authState,
                        onStartOAuth = { clientId, writeScope ->
                            authViewModel.startOAuthFlow(this, clientId, writeScope)
                        },
                        onSignInWithToken = authViewModel::signInWithToken,
                        onSwitchAccount = authViewModel::switchAccount
                    )
                } else {
                    NavHost(navController = navController, startDestination = "home") {
                        composable("home") {
                            val homeVm: HomeViewModel = hiltViewModel()
                            val homeState by homeVm.uiState.collectAsStateWithLifecycle()
                            HomeScreen(
                                activeUser = authState.activeUser,
                                uiState = homeState,
                                onRefresh = homeVm::refreshRepositories,
                                onQueryChange = homeVm::updateQuery,
                                onOwnerFilterChange = homeVm::updateOwnerFilter,
                                onLanguageFilterChange = homeVm::updateLanguageFilter,
                                onVisibilityFilterChange = homeVm::updateVisibilityFilter,
                                onToggleTrackedOnly = homeVm::toggleTrackedOnly,
                                onSortChange = homeVm::updateSort,
                                onClearFilters = homeVm::clearFilters,
                                onDismissError = homeVm::dismissError,
                                onOpenRepo = { repoId -> navController.navigate("repo/$repoId") },
                                onOpenSettings = { navController.navigate("settings") }
                            )
                        }

                        composable(
                            route = "repo/{repoId}",
                            arguments = listOf(navArgument("repoId") { type = NavType.LongType })
                        ) {
                            val detailVm: RepositoryDetailViewModel = hiltViewModel()
                            val detailState by detailVm.uiState.collectAsStateWithLifecycle()
                            RepositoryDetailScreen(
                                uiState = detailState,
                                viewModel = detailVm,
                                onBack = { navController.popBackStack() }
                            )
                        }

                        composable("settings") {
                            SettingsScreen(
                                uiState = authState,
                                onBack = { navController.popBackStack() },
                                onSwitchAccount = authViewModel::switchAccount,
                                onSignOut = authViewModel::signOut,
                                onUpdateOAuthClientId = authViewModel::updateOAuthClientId,
                                onUpdateAllowIssueCreation = authViewModel::updateAllowIssueCreation,
                                onUpdateBackgroundSync = { enabled ->
                                    authViewModel.updateBackgroundSync(this@MainActivity, enabled)
                                }
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        authViewModel.handleOAuthCallback(intent.data)
    }
}
