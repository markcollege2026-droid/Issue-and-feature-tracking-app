package io.github.markcollege2026droid.issuetracker.agentb.data.preferences

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dagger.hilt.android.qualifiers.ApplicationContext
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.ThemeMode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import javax.inject.Inject
import javax.inject.Singleton

private val Context.dataStore: DataStore<Preferences> by preferencesDataStore(
    name = "issue_tracker_agentb_prefs"
)

@Singleton
class AppPreferences @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val activeAccountKey = longPreferencesKey("active_account_github_id")
    private val oauthClientIdKey = stringPreferencesKey("oauth_client_id")
    private val issueCreationEnabledKey = booleanPreferencesKey("issue_creation_enabled")
    private val backgroundSyncEnabledKey = booleanPreferencesKey("background_sync_enabled")
    private val themeModeKey = stringPreferencesKey("theme_mode")
    private val pendingPkceVerifierKey = stringPreferencesKey("pending_pkce_verifier")
    private val pendingOAuthStateKey = stringPreferencesKey("pending_oauth_state")

    val activeAccountGithubId: Flow<Long?> = context.dataStore.data.map { it[activeAccountKey] }
    val oauthClientId: Flow<String> = context.dataStore.data.map { it[oauthClientIdKey].orEmpty() }
    val issueCreationEnabled: Flow<Boolean> = context.dataStore.data.map { it[issueCreationEnabledKey] ?: false }
    val backgroundSyncEnabled: Flow<Boolean> = context.dataStore.data.map { it[backgroundSyncEnabledKey] ?: false }
    val themeMode: Flow<ThemeMode> = context.dataStore.data.map { prefs ->
        runCatching { ThemeMode.valueOf(prefs[themeModeKey] ?: ThemeMode.SYSTEM.name) }
            .getOrDefault(ThemeMode.SYSTEM)
    }

    suspend fun getActiveAccountGithubIdSync(): Long? = activeAccountGithubId.first()
    suspend fun getOAuthClientIdSync(): String = oauthClientId.first()
    suspend fun isIssueCreationEnabledSync(): Boolean = issueCreationEnabled.first()

    suspend fun setActiveAccountGithubId(accountId: Long?) {
        context.dataStore.edit { prefs ->
            if (accountId == null) prefs.remove(activeAccountKey) else prefs[activeAccountKey] = accountId
        }
    }

    suspend fun setOAuthClientId(clientId: String) {
        context.dataStore.edit { it[oauthClientIdKey] = clientId.trim() }
    }

    suspend fun setIssueCreationEnabled(enabled: Boolean) {
        context.dataStore.edit { it[issueCreationEnabledKey] = enabled }
    }

    suspend fun setBackgroundSyncEnabled(enabled: Boolean) {
        context.dataStore.edit { it[backgroundSyncEnabledKey] = enabled }
    }

    suspend fun setThemeMode(mode: ThemeMode) {
        context.dataStore.edit { it[themeModeKey] = mode.name }
    }

    suspend fun savePendingPkce(verifier: String, state: String) {
        context.dataStore.edit {
            it[pendingPkceVerifierKey] = verifier
            it[pendingOAuthStateKey] = state
        }
    }

    suspend fun consumePendingPkce(): Pair<String, String>? {
        val prefs = context.dataStore.data.first()
        val verifier = prefs[pendingPkceVerifierKey]
        val state = prefs[pendingOAuthStateKey]
        context.dataStore.edit {
            it.remove(pendingPkceVerifierKey)
            it.remove(pendingOAuthStateKey)
        }
        return if (verifier != null && state != null) verifier to state else null
    }
}
