package io.github.markcollege2026droid.issuetracker.agenta.data.repository

import io.github.markcollege2026droid.issuetracker.agenta.data.auth.GitHubOAuthManager
import io.github.markcollege2026droid.issuetracker.agenta.data.local.dao.UserDao
import io.github.markcollege2026droid.issuetracker.agenta.data.local.entity.UserEntity
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.GitHubApiException
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.GitHubApiService
import io.github.markcollege2026droid.issuetracker.agenta.data.remote.GitHubAuthApiService
import io.github.markcollege2026droid.issuetracker.agenta.data.security.AppPreferences
import io.github.markcollege2026droid.issuetracker.agenta.data.security.AppSettings
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthRepository @Inject constructor(
    private val userDao: UserDao,
    private val preferences: AppPreferences,
    private val gitHubApi: GitHubApiService,
    private val authApi: GitHubAuthApiService
) {
    val settingsFlow: Flow<AppSettings> = preferences.settingsFlow
    val allUsersFlow: Flow<List<UserEntity>> = userDao.observeAllUsers()

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeUserFlow: Flow<UserEntity?> = preferences.activeAccountIdFlow.flatMapLatest { id ->
        if (id == null) flowOf(null) else userDao.observeById(id)
    }

    suspend fun signInWithToken(rawToken: String): Result<UserEntity> {
        val trimmed = rawToken.trim()
        if (trimmed.isBlank()) {
            return Result.failure(IllegalArgumentException("Token cannot be empty."))
        }
        return try {
            val response = gitHubApi.getAuthenticatedUser(authOverride = "Bearer $trimmed")
            when {
                response.isSuccessful -> {
                    val dto = response.body()
                        ?: return Result.failure(GitHubApiException.ServerException(response.code(), "Empty user response"))
                    val entity = UserEntity(
                        githubId = dto.id,
                        username = dto.login,
                        avatarUrl = dto.avatarUrl
                    )
                    userDao.upsert(entity)
                    preferences.saveToken(entity.githubId, trimmed)
                    preferences.setActiveAccountId(entity.githubId)
                    Result.success(entity)
                }
                response.code() == 401 -> Result.failure(GitHubApiException.AuthExpiredException("Invalid or expired GitHub token."))
                response.code() == 403 || response.code() == 429 -> Result.failure(
                    GitHubApiException.RateLimitException(response.headers()["X-RateLimit-Reset"]?.toLongOrNull())
                )
                else -> Result.failure(GitHubApiException.ServerException(response.code(), "GitHub authentication failed (${response.code()})."))
            }
        } catch (e: IOException) {
            Result.failure(GitHubApiException.NetworkUnavailableException(cause = e))
        }
    }

    suspend fun completeOAuthCallback(code: String, state: String): Result<UserEntity> {
        val session = preferences.consumePkceSession()
            ?: return Result.failure(IllegalStateException("No pending OAuth session found."))
        val (verifier, expectedState) = session
        if (state != expectedState) {
            return Result.failure(SecurityException("OAuth state mismatch. Authentication aborted."))
        }
        val clientId = preferences.settingsFlow.first().oauthClientId
        if (clientId.isBlank()) {
            return Result.failure(IllegalStateException("OAuth Client ID is not configured."))
        }
        return try {
            val response = authApi.exchangeCodeForToken(
                clientId = clientId,
                code = code,
                redirectUri = GitHubOAuthManager.REDIRECT_URI,
                codeVerifier = verifier
            )
            val body = response.body()
            val token = body?.accessToken
            if (!response.isSuccessful || token.isNullOrBlank()) {
                val msg = body?.errorDescription ?: body?.error ?: "Failed to exchange OAuth code."
                Result.failure(GitHubApiException.AuthExpiredException(msg))
            } else {
                signInWithToken(token)
            }
        } catch (e: IOException) {
            Result.failure(GitHubApiException.NetworkUnavailableException(cause = e))
        }
    }

    suspend fun switchAccount(githubId: Long) {
        preferences.setActiveAccountId(githubId)
    }

    suspend fun signOutActiveAccount() {
        val activeId = preferences.getActiveAccountId() ?: return
        preferences.clearToken(activeId)
        val remaining = userDao.observeAllUsers().first().filter { it.githubId != activeId }
        val nextWithToken = remaining.firstOrNull { preferences.getToken(it.githubId) != null }
        preferences.setActiveAccountId(nextWithToken?.githubId)
    }

    suspend fun setOAuthClientId(clientId: String) = preferences.setOAuthClientId(clientId)
    suspend fun setAllowGitHubIssueCreation(enabled: Boolean) = preferences.setAllowGitHubIssueCreation(enabled)
    suspend fun setBackgroundSyncEnabled(enabled: Boolean) = preferences.setBackgroundSyncEnabled(enabled)
    suspend fun savePkceSession(verifier: String, state: String) = preferences.savePkceSession(verifier, state)
}
