package io.github.markcollege2026droid.issuetracker.agenta.ui.auth

import android.content.Context
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.markcollege2026droid.issuetracker.agenta.data.auth.GitHubOAuthManager
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.UserEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.repository.AuthRepository
import io.github.markcollege2026droid.issuetracker.agenta.data.security.AppSettings
import io.github.markcollege2026droid.issuetracker.agenta.worker.SyncWorker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AuthUiState(
    val activeUser: UserEntity? = null,
    val allUsers: List<UserEntity> = emptyList(),
    val settings: AppSettings = AppSettings(),
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val statusMessage: String? = null
)

@HiltViewModel
class AuthViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val oauthManager: GitHubOAuthManager
) : ViewModel() {

    private val loadingFlow = MutableStateFlow(false)
    private val errorFlow = MutableStateFlow<String?>(null)
    private val statusFlow = MutableStateFlow<String?>(null)

    val uiState: StateFlow<AuthUiState> = combine(
        authRepository.activeUserFlow,
        authRepository.allUsersFlow,
        authRepository.settingsFlow,
        loadingFlow,
        combine(errorFlow, statusFlow) { err, st -> err to st }
    ) { activeUser, allUsers, settings, isLoading, (error, status) ->
        AuthUiState(
            activeUser = activeUser,
            allUsers = allUsers,
            settings = settings,
            isLoading = isLoading,
            errorMessage = error,
            statusMessage = status
        )
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), AuthUiState())

    fun startOAuthFlow(context: Context, clientId: String, requestIssueWriteScope: Boolean) {
        val trimmed = clientId.trim()
        if (trimmed.isBlank()) {
            errorFlow.value = "Enter your GitHub OAuth App Client ID first, or sign in with a Personal Access Token."
            return
        }
        viewModelScope.launch {
            errorFlow.value = null
            authRepository.setOAuthClientId(trimmed)
            val pkce = oauthManager.generatePkceParams()
            authRepository.savePkceSession(pkce.codeVerifier, pkce.state)
            val uri = oauthManager.buildAuthorizeUri(trimmed, pkce, requestIssueWriteScope)
            oauthManager.launchCustomTab(context, uri)
        }
    }

    fun handleOAuthCallback(uri: Uri?) {
        val parsed = oauthManager.parseCallbackUri(uri) ?: return
        val (code, state) = parsed
        viewModelScope.launch {
            loadingFlow.value = true
            errorFlow.value = null
            val result = authRepository.completeOAuthCallback(code, state)
            loadingFlow.value = false
            result.onSuccess { user ->
                statusFlow.value = "Signed in as ${user.username}"
            }.onFailure { err ->
                errorFlow.value = err.message ?: "OAuth sign-in failed."
            }
        }
    }

    fun signInWithToken(token: String) {
        viewModelScope.launch {
            loadingFlow.value = true
            errorFlow.value = null
            val result = authRepository.signInWithToken(token)
            loadingFlow.value = false
            result.onSuccess { user ->
                statusFlow.value = "Signed in as ${user.username}"
            }.onFailure { err ->
                errorFlow.value = err.message ?: "Authentication failed."
            }
        }
    }

    fun switchAccount(githubId: Long) {
        viewModelScope.launch {
            authRepository.switchAccount(githubId)
        }
    }

    fun signOut() {
        viewModelScope.launch {
            authRepository.signOutActiveAccount()
        }
    }

    fun updateOAuthClientId(clientId: String) {
        viewModelScope.launch {
            authRepository.setOAuthClientId(clientId)
        }
    }

    fun updateAllowIssueCreation(enabled: Boolean) {
        viewModelScope.launch {
            authRepository.setAllowGitHubIssueCreation(enabled)
        }
    }

    fun updateBackgroundSync(context: Context, enabled: Boolean) {
        viewModelScope.launch {
            authRepository.setBackgroundSyncEnabled(enabled)
            if (enabled) SyncWorker.schedule(context) else SyncWorker.cancel(context)
        }
    }

    fun clearMessages() {
        errorFlow.value = null
        statusFlow.value = null
    }
}
