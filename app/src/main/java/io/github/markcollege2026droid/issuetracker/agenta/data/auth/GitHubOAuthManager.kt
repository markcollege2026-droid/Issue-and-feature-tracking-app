package io.github.markcollege2026droid.issuetracker.agenta.data.auth

import android.content.Context
import android.net.Uri
import android.util.Base64
import androidx.browser.customtabs.CustomTabsIntent
import java.security.MessageDigest
import java.security.SecureRandom
import javax.inject.Inject
import javax.inject.Singleton

data class PkceParams(
    val codeVerifier: String,
    val codeChallenge: String,
    val state: String
)

@Singleton
class GitHubOAuthManager @Inject constructor() {

    fun generatePkceParams(): PkceParams {
        val random = SecureRandom()
        val verifierBytes = ByteArray(32)
        random.nextBytes(verifierBytes)
        val verifier = Base64.encodeToString(
            verifierBytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )

        val digest = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        val challenge = Base64.encodeToString(
            digest,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )

        val stateBytes = ByteArray(16)
        random.nextBytes(stateBytes)
        val state = Base64.encodeToString(
            stateBytes,
            Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING
        )

        return PkceParams(codeVerifier = verifier, codeChallenge = challenge, state = state)
    }

    fun buildAuthorizeUri(
        clientId: String,
        pkce: PkceParams,
        requestIssueWriteScope: Boolean
    ): Uri {
        val scope = if (requestIssueWriteScope) "read:user repo" else "read:user public_repo"
        return Uri.parse("https://github.com/login/oauth/authorize")
            .buildUpon()
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("scope", scope)
            .appendQueryParameter("state", pkce.state)
            .appendQueryParameter("code_challenge", pkce.codeChallenge)
            .appendQueryParameter("code_challenge_method", "S256")
            .build()
    }

    fun launchCustomTab(context: Context, authorizeUri: Uri) {
        val customTabsIntent = CustomTabsIntent.Builder()
            .setShowTitle(true)
            .build()
        customTabsIntent.launchUrl(context, authorizeUri)
    }

    fun parseCallbackUri(uri: Uri?): Pair<String, String>? {
        if (uri == null) return null
        if (uri.scheme != CALLBACK_SCHEME || uri.host != CALLBACK_HOST) return null
        val code = uri.getQueryParameter("code") ?: return null
        val state = uri.getQueryParameter("state") ?: return null
        return code to state
    }

    companion object {
        const val CALLBACK_SCHEME = "issuetracker-agenta"
        const val CALLBACK_HOST = "oauth"
        const val REDIRECT_URI = "$CALLBACK_SCHEME://$CALLBACK_HOST/callback"
    }
}
