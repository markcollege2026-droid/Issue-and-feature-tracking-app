package dev.repositorytracker

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceJourneysTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    @get:Rule val compose = createEmptyComposeRule()

    @Test fun sampleWorkspaceRestoresBugsSectionAndOpensAndClosesEditor() {
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            waitForTag("open-sample-workspace")
            compose.onNodeWithTag("open-sample-workspace").performClick()
            waitForTag("repository-grid")
            compose.onNodeWithTag("repository-grid").performScrollToKey(-101L)
            compose.onNodeWithTag("repository--101").assertIsDisplayed().performClick()
            compose.onNodeWithTag("repository-tab-bugs").assertIsDisplayed().performClick().assertIsSelected()

            activity.recreate()
            waitForTag("repository-tab-bugs")
            compose.onNodeWithTag("repository-tab-bugs").assertIsSelected()
            compose.onNodeWithTag("repository-create-item").assertIsDisplayed().performClick()
            waitForTag("bug-editor")
            compose.onNodeWithTag("bug-editor").assertIsDisplayed()
            compose.onNodeWithContentDescription("Close editor").assertIsDisplayed().performClick()
            compose.onNodeWithTag("bug-editor").assertDoesNotExist()
            compose.onNodeWithTag("repository-tab-bugs").assertIsSelected()

            compose.onNodeWithContentDescription("Back to repositories").performClick()
            compose.onNodeWithTag("repository-grid").assertIsDisplayed()
        }
    }

    private fun waitForTag(tag: String) = compose.waitUntil(timeoutMillis = 12_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun androidKeystoreStoresCiphertextAndRejectsTamperingWithoutReadingOtherSlots() {
        val context = instrumentation.targetContext
        val vault = TokenVault(context)
        val prefs = context.getSharedPreferences("oauth_ciphertext", Context.MODE_PRIVATE)
        val id = Long.MAX_VALUE
        try {
            vault.set(id, false, "ghu_read_fixture")
            vault.set(id, true, "ghu_write_fixture")
            assertEquals("ghu_read_fixture", vault.get(id, false))
            assertEquals("ghu_write_fixture", vault.get(id, true))
            val read = "$id:read"
            val write = "$id:write"
            assertFalse(prefs.getString(read, "").orEmpty().contains("ghu_read_fixture"))
            // Copy authentic ciphertext into a different slot; AES-GCM AAD must reject it.
            prefs.edit().putString(read, prefs.getString(write, null)).commit()
            assertNull(vault.get(id, false))
            assertFalse(prefs.contains(read))
            assertEquals("ghu_write_fixture", vault.get(id, true))
        } finally {
            vault.clear(id, false)
            vault.clear(id, true)
        }
    }
}
