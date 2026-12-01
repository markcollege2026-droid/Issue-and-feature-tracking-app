package io.github.markcollege2026droid.issuetracker.agentb.ui.auth

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import dagger.hilt.android.lifecycle.HiltViewModel
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.UserEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.preferences.AppPreferences
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.SyncResult
import io.github.markcollege2026droid.issuetracker.agentb.data.repository.AuthRepository
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import javax.inject.Inject

data class AuthUiState(
    val isLoading: Boolean = false,
    val errorMessage: String? = null,
    val oauthClientIdInput: String = "",
    val patInput: String = "",
    val requestIssueWriteScope: Boolean = false,
    val pendingAuthorizeUri: Uri? = null
)

@HiltViewModel
class AuthViewModel @Inject constructor(
    private val authRepository: AuthRepository,
    private val appPreferences: AppPreferences
) : ViewModel() {

    private val _uiState = MutableStateFlow(AuthUiState())
    val uiState: StateFlow<AuthUiState> = _uiState.asStateFlow()

    val activeUser: StateFlow<UserEntity?> = authRepository.activeUser
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    val savedAccounts: StateFlow<List<UserEntity>> = authRepository.savedAccounts
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        viewModelScope.launch {
            appPreferences.oauthClientId.collect { savedClientId ->
                _uiState.update { state ->
                    if (state.oauthClientIdInput.isBlank() && savedClientId.isNotBlank()) {
                        state.copy(oauthClientIdInput = savedClientId)
                    } else {
                        state
                    }
                }
            }
        }
    }

    fun onOAuthClientIdChanged(value: String) {
        _uiState.update { it.copy(oauthClientIdInput = value, errorMessage = null) }
    }

    fun onPatChanged(value: String) {
        _uiState.update { it.copy(patInput = value, errorMessage = null) }
    }

    fun onRequestIssueWriteScopeChanged(enabled: Boolean) {
        _uiState.update { it.copy(requestIssueWriteScope = enabled) }
    }

    fun startOAuthFlow() {
        val clientId = _uiState.value.oauthClientIdInput.trim()
        if (clientId.isBlank()) {
            _uiState.update {
                it.copy(errorMessage = "Enter your GitHub OAuth App Client ID first, or sign in with a Personal Access Token below.")
            }
            return
        }
        viewModelScope.launch {
            appPreferences.setOAuthClientId(clientId)
            val uri = authRepository.buildOAuthAuthorizeUri(
                clientId = clientId,
                requestIssueWriteScope = _uiState.value.requestIssueWriteScope
            )
            _uiState.update { it.copy(pendingAuthorizeUri = uri, errorMessage = null) }
        }
    }

    fun consumeAuthorizeUri() {
        _uiState.update { it.copy(pendingAuthorizeUri = null) }
    }

    fun handleOAuthCallback(uri: Uri) {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            when (val result = authRepository.handleOAuthCallback(uri)) {
                is SyncResult.Success -> _uiState.update { it.copy(isLoading = false, errorMessage = null) }
                is SyncResult.Unauthorized -> _uiState.update { it.copy(isLoading = false, errorMessage = result.message) }
                is SyncResult.RateLimited -> _uiState.update { it.copy(isLoading = false, errorMessage = result.message) }
                is SyncResult.NetworkError -> _uiState.update { it.copy(isLoading = false, errorMessage = result.message) }
                is SyncResult.Error -> _uiState.update { it.copy(isLoading = false, errorMessage = result.message) }
            }
        }
    }

    fun signInWithPat() {
        val token = _uiState.value.patInput.trim()
        if (token.isBlank()) {
            _uiState.update { it.copy(errorMessage = "Please enter a GitHub Personal Access Token.") }
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, errorMessage = null) }
            when (val result = authRepository.signInWithPersonalAccessToken(token)) {
                is SyncResult.Success -> _uiState.update { it.copy(isLoading = false, patInput = "", errorMessage = null) }
                is SyncResult.Unauthorized -> _uiState.update { it.copy(isLoading = false, errorMessage = result.message) }
                is SyncResult.RateLimited -> _uiState.update { it.copy(isLoading = false, errorMessage = result.message) }
                is SyncResult.NetworkError -> _uiState.update { it.copy(isLoading = false, errorMessage = result.message) }
                is SyncResult.Error -> _uiState.update { it.copy(isLoading = false, errorMessage = result.message) }
            }
        }
    }

    fun switchAccount(accountGithubId: Long) {
        viewModelScope.launch {
            val ok = authRepository.switchAccount(accountGithubId)
            if (!ok) {
                _uiState.update { it.copy(errorMessage = "Saved token for that account is missing or expired. Please sign in again.") }
            }
        }
    }
}
