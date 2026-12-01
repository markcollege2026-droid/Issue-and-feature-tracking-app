package io.github.markcollege2026droid.issuetracker.agentb

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dagger.hilt.android.AndroidEntryPoint
import io.github.markcollege2026droid.issuetracker.agentb.data.preferences.AppPreferences
import io.github.markcollege2026droid.issuetracker.agentb.domain.model.ThemeMode
import io.github.markcollege2026droid.issuetracker.agentb.ui.navigation.AppNavHost
import io.github.markcollege2026droid.issuetracker.agentb.ui.theme.IssueTrackerTheme
import javax.inject.Inject

@AndroidEntryPoint
class MainActivity : ComponentActivity() {

    @Inject
    lateinit var appPreferences: AppPreferences

    private val oauthCallbackUri = mutableStateOf<Uri?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        captureOAuthIntent(intent)

        setContent {
            val themeMode by appPreferences.themeMode.collectAsStateWithLifecycle(initialValue = ThemeMode.SYSTEM)
            IssueTrackerTheme(themeMode = themeMode) {
                AppNavHost(
                    oauthCallbackUri = oauthCallbackUri.value,
                    onConsumeOAuthCallback = { oauthCallbackUri.value = null }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        captureOAuthIntent(intent)
    }

    private fun captureOAuthIntent(intent: Intent?) {
        val data = intent?.data ?: return
        if (data.scheme == "issuetracker-agentb" && data.host == "oauth") {
            oauthCallbackUri.value = data
        }
    }
}
