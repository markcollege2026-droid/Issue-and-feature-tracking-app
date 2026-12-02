package dev.repositorytracker

import android.content.Context
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class DeviceJourneysTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val device = UiDevice.getInstance(instrumentation)
    private fun find(text: String) = requireNotNull(device.wait(Until.findObject(By.textContains(text)), 12_000)) { "Missing UI label: $text" }
    private fun button(description: String) = requireNotNull(device.wait(Until.findObject(By.desc(description)), 10_000)) { "Missing button: $description" }
    private fun repository(): androidx.test.uiautomator.UiObject2 {
        repeat(5) {
            device.wait(Until.findObject(By.textContains("Timer App")), 1_500)?.let { return it }
            val x = device.displayWidth / 2
            device.swipe(x, device.displayHeight * 4 / 5, x, device.displayHeight / 3, 25)
        }
        return find("Timer App")
    }

    @Test fun sampleWorkspaceOpensRepositoryAndPreservesNavigationOnRecreate() {
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            find("Open sample workspace").click()
            find("All repositories")
            repository().click()
            button("Back to repositories")
            find("New feature")
            requireNotNull(device.findObjects(By.text("Bugs")).maxByOrNull { it.visibleBounds.centerY() }) { "Missing Bugs tab" }.click()
            find("New bug")
            activity.recreate()
            button("Back to repositories")
            find("New bug").click()
            button("Close editor").click()
            button("Back to repositories").click()
            find("All repositories")
        }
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
