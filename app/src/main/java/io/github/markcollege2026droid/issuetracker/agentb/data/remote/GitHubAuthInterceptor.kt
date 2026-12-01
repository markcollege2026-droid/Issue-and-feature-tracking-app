package io.github.markcollege2026droid.issuetracker.agentb.data.remote

import io.github.markcollege2026droid.issuetracker.agentb.data.preferences.AppPreferences
import io.github.markcollege2026droid.issuetracker.agentb.data.security.TokenStorage
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.Response
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class GitHubAuthInterceptor @Inject constructor(
    private val appPreferences: AppPreferences,
    private val tokenStorage: TokenStorage
) : Interceptor {
    override fun intercept(chain: Interceptor.Chain): Response {
        val original = chain.request()
        val builder = original.newBuilder()
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")

        if (original.header("Authorization") == null) {
            val activeAccountId = runBlocking { appPreferences.getActiveAccountGithubIdSync() }
            val token = activeAccountId?.let { tokenStorage.getToken(it) }
            if (!token.isNullOrBlank()) {
                builder.header("Authorization", "Bearer $token")
            }
        }
        return chain.proceed(builder.build())
    }
}
