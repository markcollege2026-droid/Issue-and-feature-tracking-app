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
            compose.onNodeWithTag("connect-pat").performClick()
            compose.onNodeWithTag("pat-input").assertIsDisplayed()
            compose.onNodeWithTag("pat-cancel").performClick()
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

            compose.onNodeWithTag("repository-create-item").performClick()
            waitForTag("bug-title")
            compose.onNodeWithTag("bug-title").performTextInput("Unsaved rotation fixture")
            activity.recreate()
            waitForTag("bug-title")
            compose.onNodeWithTag("bug-title").assertTextContains("Unsaved rotation fixture")
            compose.onNodeWithContentDescription("Close editor").performClick()
            compose.onNodeWithText("Discard changes").performClick()
            compose.onNodeWithTag("bug-editor").assertDoesNotExist()

            compose.onNodeWithContentDescription("Back to repositories").performClick()
            compose.onNodeWithTag("repository-grid").assertIsDisplayed()
        }
    }

    private fun waitForTag(tag: String) = compose.waitUntil(timeoutMillis = 12_000) {
        compose.onAllNodesWithTag(tag).fetchSemanticsNodes().isNotEmpty()
    }

    @Test fun encryptedBrowserAttemptSurvivesRecreationAndAcceptsOnlyOneReturn() {
        val context = instrumentation.targetContext
        val vault = TokenVault(context)
        val prefs = context.getSharedPreferences("oauth_ciphertext", Context.MODE_PRIVATE)
        val state = "s".repeat(43)
        val verifier = "v".repeat(43)
        val host = "signin.example.com"
        val result = "r".repeat(43)
        val pending = BrowserPending(vault)
        try {
            pending.save(PendingBrowser("x".repeat(43), state, verifier, "Iv23readfixture", null, false, host, now() + 60_000))
            assertFalse(prefs.getString("pending-browser-v1", "")!!.contains(verifier))
            val reopened = BrowserPending(TokenVault(context))
            assertEquals(verifier, reopened.load(host)?.verifier)
            assertFalse(reopened.accept("https://invalid.example.com/oauth/return?state=$state&result=$result", host))
            val link = "https://$host/oauth/return?state=$state&result=$result"
            assertTrue(reopened.accept(link, host))
            assertFalse(pending.accept(link, host))
            assertEquals(result, BrowserPending(TokenVault(context)).load(host)?.grant)
            reopened.clear()
            assertNull(pending.load(host))
        } finally { pending.clear() }
    }

    @Test fun androidKeystoreStoresCiphertextAndRejectsTamperingWithoutReadingOtherSlots() {
        val context = instrumentation.targetContext
        val vault = TokenVault(context)
        val prefs = context.getSharedPreferences("oauth_ciphertext", Context.MODE_PRIVATE)
        val id = Long.MAX_VALUE
        try {
            vault.save(id, false, Credential("ghu_read_fixture", AuthMethod.DEVICE, "Iv23readfixture", "ghr_read_fixture"))
            vault.set(id, true, "ghu_write_fixture")
            assertEquals("ghu_read_fixture", vault.get(id, false))
            assertEquals("ghu_write_fixture", vault.get(id, true))
            assertEquals("ghr_read_fixture", TokenVault(context).load(id, false)?.refresh)
            val read = "$id:read"
            val write = "$id:write"
            assertFalse(prefs.getString(read, "").orEmpty().contains("ghu_read_fixture"))
            assertFalse(prefs.getString(read, "").orEmpty().contains("ghr_read_fixture"))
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
