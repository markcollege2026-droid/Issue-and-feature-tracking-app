package io.github.markcollege2026droid.issuetracker.agentb.ui.navigation

import android.net.Uri
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import io.github.markcollege2026droid.issuetracker.agentb.ui.auth.AuthScreen
import io.github.markcollege2026droid.issuetracker.agentb.ui.auth.AuthViewModel
import io.github.markcollege2026droid.issuetracker.agentb.ui.home.HomeScreen
import io.github.markcollege2026droid.issuetracker.agentb.ui.home.HomeViewModel
import io.github.markcollege2026droid.issuetracker.agentb.ui.repo.RepositoryDetailScreen
import io.github.markcollege2026droid.issuetracker.agentb.ui.repo.RepositoryViewModel
import io.github.markcollege2026droid.issuetracker.agentb.ui.settings.SettingsScreen
import io.github.markcollege2026droid.issuetracker.agentb.ui.settings.SettingsViewModel

@Composable
fun AppNavHost(
    oauthCallbackUri: Uri?,
    onConsumeOAuthCallback: () -> Unit
) {
    val navController = rememberNavController()
    val authViewModel: AuthViewModel = hiltViewModel()
    val activeUser by authViewModel.activeUser.collectAsStateWithLifecycle()

    LaunchedEffect(oauthCallbackUri) {
        if (oauthCallbackUri != null) {
            authViewModel.handleOAuthCallback(oauthCallbackUri)
            onConsumeOAuthCallback()
        }
    }

    LaunchedEffect(activeUser) {
        val currentRoute = navController.currentDestination?.route
        if (activeUser != null && currentRoute == "auth") {
            navController.navigate("home") {
                popUpTo("auth") { inclusive = true }
            }
        } else if (activeUser == null && currentRoute != null && currentRoute != "auth") {
            navController.navigate("auth") {
                popUpTo(0) { inclusive = true }
            }
        }
    }

    NavHost(
        navController = navController,
        startDestination = if (activeUser != null) "home" else "auth"
    ) {
        composable("auth") {
            AuthScreen(viewModel = authViewModel)
        }
        composable("home") {
            val homeViewModel: HomeViewModel = hiltViewModel()
            HomeScreen(
                viewModel = homeViewModel,
                onSelectRepository = { repoId -> navController.navigate("repo/$repoId") },
                onOpenSettings = { navController.navigate("settings") }
            )
        }
        composable(
            route = "repo/{repoId}",
            arguments = listOf(navArgument("repoId") { type = NavType.LongType })
        ) {
            val repoViewModel: RepositoryViewModel = hiltViewModel()
            RepositoryDetailScreen(
                viewModel = repoViewModel,
                onNavigateBack = { navController.popBackStack() }
            )
        }
        composable("settings") {
            val settingsViewModel: SettingsViewModel = hiltViewModel()
            SettingsScreen(
                viewModel = settingsViewModel,
                onNavigateBack = { navController.popBackStack() },
                onAddAnotherAccount = { navController.navigate("auth") }
            )
        }
    }
}
