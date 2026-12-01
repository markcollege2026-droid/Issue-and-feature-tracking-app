package io.github.markcollege2026droid.issuetracker.agentb.ui.settings

import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.UserEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.preferences.AppPreferences
import io.github.markcollege2026droid.issuetracker.agentb.data.repository.AuthRepository
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.ThemeMode
import io.github.markcollege2026droid.issuetracker.agentb.worker.GitHubSyncWorker
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class SettingsUiState(
    val activeUser: UserEntity? = null,
    val savedAccounts: List<UserEntity> = emptyList(),
    val issueCreationEnabled: Boolean = false,
    val backgroundSyncEnabled: Boolean = false,
    val themeMode: ThemeMode = ThemeMode.SYSTEM,
    val oauthClientId: String = ""
)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    @ApplicationContext private val context: Context,
    private val authRepository: AuthRepository,
    private val appPreferences: AppPreferences
) : ViewModel() {

    val uiState: StateFlow<SettingsUiState> = combine(
        authRepository.activeUser,
        authRepository.savedAccounts,
        appPreferences.issueCreationEnabled,
        appPreferences.backgroundSyncEnabled,
        combine(appPreferences.themeMode, appPreferences.oauthClientId) { theme, clientId -> theme to clientId }
    ) { user, accounts, issueCreation, bgSync, (theme, clientId) ->
        SettingsUiState(
            activeUser = user,
            savedAccounts = accounts,
            issueCreationEnabled = issueCreation,
            backgroundSyncEnabled = bgSync,
            themeMode = theme,
            oauthClientId = clientId
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), SettingsUiState())

    fun setIssueCreationEnabled(enabled: Boolean) {
        viewModelScope.launch { appPreferences.setIssueCreationEnabled(enabled) }
    }

    fun setBackgroundSyncEnabled(enabled: Boolean) {
        viewModelScope.launch {
            appPreferences.setBackgroundSyncEnabled(enabled)
            if (enabled) GitHubSyncWorker.schedule(context) else GitHubSyncWorker.cancel(context)
        }
    }

    fun setThemeMode(mode: ThemeMode) {
        viewModelScope.launch { appPreferences.setThemeMode(mode) }
    }

    fun saveOAuthClientId(clientId: String) {
        viewModelScope.launch { appPreferences.setOAuthClientId(clientId) }
    }

    fun switchAccount(accountGithubId: Long) {
        viewModelScope.launch { authRepository.switchAccount(accountGithubId) }
    }

    fun signOut() {
        viewModelScope.launch { authRepository.signOutActiveAccount() }
    }
}
