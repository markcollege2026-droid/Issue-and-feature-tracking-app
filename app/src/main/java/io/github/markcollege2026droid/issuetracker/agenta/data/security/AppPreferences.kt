package io.github.markcollege2026droid.issuetracker.agenta.data.security

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "issue_tracker_agenta_prefs"
)

data class AppSettings(
    val activeAccountId: Long? = null,
    val oauthClientId: String = "",
    val allowGitHubIssueCreation: Boolean = false,
    val backgroundSyncEnabled: Boolean = false
)

@Singleton
class AppPreferences @Inject constructor(
    @ApplicationContext private val context: Context,
    private val crypto: KeystoreCryptoManager
) {
    private object Keys {
        val ACTIVE_ACCOUNT_ID = longPreferencesKey("active_account_id")
        val OAUTH_CLIENT_ID = stringPreferencesKey("oauth_client_id")
        val ALLOW_ISSUE_CREATION = booleanPreferencesKey("allow_github_issue_creation")
        val BACKGROUND_SYNC_ENABLED = booleanPreferencesKey("background_sync_enabled")
        val PKCE_VERIFIER = stringPreferencesKey("pkce_verifier")
        val PKCE_STATE = stringPreferencesKey("pkce_state")
        fun tokenKey(accountId: Long) = stringPreferencesKey("enc_token_$accountId")
    }

    val settingsFlow: Flow<AppSettings> = context.dataStore.data.map { prefs ->
        AppSettings(
            activeAccountId = prefs[Keys.ACTIVE_ACCOUNT_ID],
            oauthClientId = prefs[Keys.OAUTH_CLIENT_ID].orEmpty(),
            allowGitHubIssueCreation = prefs[Keys.ALLOW_ISSUE_CREATION] ?: false,
            backgroundSyncEnabled = prefs[Keys.BACKGROUND_SYNC_ENABLED] ?: false
        )
    }

    val activeAccountIdFlow: Flow<Long?> = context.dataStore.data.map { it[Keys.ACTIVE_ACCOUNT_ID] }

    suspend fun getActiveAccountId(): Long? = activeAccountIdFlow.first()

    suspend fun setActiveAccountId(accountId: Long?) {
        context.dataStore.edit { prefs ->
            if (accountId == null) {
                prefs.remove(Keys.ACTIVE_ACCOUNT_ID)
            } else {
                prefs[Keys.ACTIVE_ACCOUNT_ID] = accountId
            }
        }
    }

    suspend fun saveToken(accountId: Long, rawToken: String) {
        val encrypted = crypto.encrypt(rawToken)
        context.dataStore.edit { prefs ->
            prefs[Keys.tokenKey(accountId)] = encrypted
        }
    }

    suspend fun getToken(accountId: Long): String? {
        val encrypted = context.dataStore.data.first()[Keys.tokenKey(accountId)] ?: return null
        return runCatching { crypto.decrypt(encrypted) }.getOrNull()
    }

    suspend fun getActiveToken(): String? {
        val activeId = getActiveAccountId() ?: return null
        return getToken(activeId)
    }

    suspend fun clearToken(accountId: Long) {
        context.dataStore.edit { prefs ->
            prefs.remove(Keys.tokenKey(accountId))
        }
    }

    suspend fun setOAuthClientId(clientId: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.OAUTH_CLIENT_ID] = clientId.trim()
        }
    }

    suspend fun setAllowGitHubIssueCreation(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.ALLOW_ISSUE_CREATION] = enabled
        }
    }

    suspend fun setBackgroundSyncEnabled(enabled: Boolean) {
        context.dataStore.edit { prefs ->
            prefs[Keys.BACKGROUND_SYNC_ENABLED] = enabled
        }
    }

    suspend fun savePkceSession(verifier: String, state: String) {
        context.dataStore.edit { prefs ->
            prefs[Keys.PKCE_VERIFIER] = verifier
            prefs[Keys.PKCE_STATE] = state
        }
    }

    suspend fun consumePkceSession(): Pair<String, String>? {
        val prefs = context.dataStore.data.first()
        val verifier = prefs[Keys.PKCE_VERIFIER]
        val state = prefs[Keys.PKCE_STATE]
        context.dataStore.edit {
            it.remove(Keys.PKCE_VERIFIER)
            it.remove(Keys.PKCE_STATE)
        }
        return if (verifier != null && state != null) verifier to state else null
    }
}
