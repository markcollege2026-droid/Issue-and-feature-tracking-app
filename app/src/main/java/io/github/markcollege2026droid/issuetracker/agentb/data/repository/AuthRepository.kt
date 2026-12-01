package io.github.markcollege2026droid.issuetracker.agentb.data.repository

import android.net.Uri
import io.github.markcollege2026droid.issuetracker.agentb.BuildConfig
import io.github.markcollege2026droid.issuetracker.agentb.data.local.dao.UserDao
import io.github.markcollege2026droid.issuetracker.agentb.data.local.entity.UserEntity
import io.github.markcollege2026droid.issuetracker.agentb.data.preferences.AppPreferences
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.GitHubApiService
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.GitHubOAuthService
import io.github.markcollege2026droid.issuetracker.agentb.data.remote.SyncResult
import io.github.markcollege2026droid.issuetracker.agentb.data.security.PkceHelper
import io.github.markcollege2026droid.issuetracker.agentb.data.security.TokenStorage
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class AuthRepository @Inject constructor(
    private val userDao: UserDao,
    private val appPreferences: AppPreferences,
    private val tokenStorage: TokenStorage,
    private val gitHubApiService: GitHubApiService,
    private val gitHubOAuthService: GitHubOAuthService
) {
    val savedAccounts: Flow<List<UserEntity>> = userDao.observeAllUsers()

    @OptIn(ExperimentalCoroutinesApi::class)
    val activeUser: Flow<UserEntity?> = appPreferences.activeAccountGithubId.flatMapLatest { id ->
        if (id == null) flowOf(null) else userDao.observeUserById(id)
    }

    suspend fun buildOAuthAuthorizeUri(clientId: String, requestIssueWriteScope: Boolean): Uri {
        val verifier = PkceHelper.generateCodeVerifier()
        val challenge = PkceHelper.generateCodeChallenge(verifier)
        val state = PkceHelper.generateState()
        appPreferences.savePendingPkce(verifier, state)

        val scope = if (requestIssueWriteScope) "repo" else "read:user repo"
        return Uri.parse("https://github.com/login/oauth/authorize").buildUpon()
            .appendQueryParameter("client_id", clientId.trim())
            .appendQueryParameter("redirect_uri", BuildConfig.OAUTH_REDIRECT_URI)
            .appendQueryParameter("scope", scope)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .build()
    }

    suspend fun handleOAuthCallback(uri: Uri): SyncResult<UserEntity> {
        val error = uri.getQueryParameter("error")
        if (!error.isNullOrBlank()) {
            val desc = uri.getQueryParameter("error_description") ?: error
            return SyncResult.Error("GitHub OAuth failed: $desc")
        }

        val code = uri.getQueryParameter("code")
        val returnedState = uri.getQueryParameter("state")
        if (code.isNullOrBlank() || returnedState.isNullOrBlank()) {
            return SyncResult.Error("Invalid OAuth callback parameters.")
        }

        val pending = appPreferences.consumePendingPkce()
            ?: return SyncResult.Error("OAuth session expired. Please try signing in again.")

        val (verifier, expectedState) = pending
        if (returnedState != expectedState) {
            return SyncResult.Error("OAuth state mismatch. Sign-in aborted for security.")
        }

        val clientId = appPreferences.getOAuthClientIdSync()
        if (clientId.isBlank()) {
            return SyncResult.Error("OAuth Client ID is not configured.")
        }

        return try {
            val tokenResponse = gitHubOAuthService.exchangeCodeForToken(
                clientId = clientId,
                code = code,
                redirectUri = BuildConfig.OAUTH_REDIRECT_URI,
                codeVerifier = verifier
            )
            val body = tokenResponse.body()
            if (!tokenResponse.isSuccessful || body == null) {
                return SyncResult.Error("Token exchange failed (HTTP ${tokenResponse.code()}).")
            }
            if (!body.error.isNullOrBlank()) {
                return SyncResult.Error(body.errorDescription ?: body.error)
            }
            val accessToken = body.accessToken
                ?: return SyncResult.Error("No access token returned by GitHub.")

            completeSignInWithToken(accessToken)
        } catch (_: IOException) {
            SyncResult.NetworkError("Network error during GitHub OAuth sign-in.")
        } catch (e: Exception) {
            SyncResult.Error("OAuth sign-in error: ${e.message ?: "Unknown error"}")
        }
    }

    suspend fun signInWithPersonalAccessToken(rawToken: String): SyncResult<UserEntity> {
        val token = rawToken.trim()
        if (token.isBlank()) {
            return SyncResult.Error("Please enter a valid GitHub token.")
        }
        return completeSignInWithToken(token)
    }

    private suspend fun completeSignInWithToken(token: String): SyncResult<UserEntity> {
        return try {
            val response = gitHubApiService.getAuthenticatedUser("Bearer $token")
            when {
                response.isSuccessful -> {
                    val dto = response.body() ?: return SyncResult.Error("Empty user response from GitHub.")
                    val user = UserEntity(
                        githubId = dto.id,
                        username = dto.login,
                        displayName = dto.name,
                        avatarUrl = dto.avatarUrl
                    )
                    tokenStorage.saveToken(user.githubId, token)
                    userDao.upsertUser(user)
                    appPreferences.setActiveAccountGithubId(user.githubId)
                    SyncResult.Success(user)
                }
                response.code() == 401 -> SyncResult.Unauthorized("Invalid or revoked GitHub token.")
                response.code() == 403 -> SyncResult.RateLimited(
                    response.headers()["X-RateLimit-Reset"]?.toLongOrNull(),
                    "GitHub rejected the request (HTTP 403)."
                )
                else -> SyncResult.Error("GitHub authentication failed (HTTP ${response.code()}).")
            }
        } catch (_: IOException) {
            SyncResult.NetworkError("Unable to reach GitHub. Check your internet connection.")
        } catch (e: Exception) {
            SyncResult.Error("Authentication failed: ${e.message ?: "Unknown error"}")
        }
    }

    suspend fun switchAccount(accountGithubId: Long): Boolean {
        val user = userDao.getUserById(accountGithubId) ?: return false
        val hasToken = !tokenStorage.getToken(user.githubId).isNullOrBlank()
        if (!hasToken) return false
        appPreferences.setActiveAccountGithubId(user.githubId)
        return true
    }

    suspend fun signOutActiveAccount() {
        val activeId = appPreferences.getActiveAccountGithubIdSync() ?: return
        tokenStorage.removeToken(activeId)
        appPreferences.setActiveAccountGithubId(null)
    }
}
