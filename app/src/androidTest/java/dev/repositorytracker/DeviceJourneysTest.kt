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
    private fun find(text: String) = requireNotNull(device.wait(Until.findObject(By.text(text)), 12_000)) { "Missing UI label: $text" }
    private fun repository() = device.wait(Until.findObject(By.text("Timer App")), 3_000) ?: run {
        // Compact emulator profiles can put the first repository card below the summary and filters.
        val x = device.displayWidth / 2
        device.swipe(x, device.displayHeight * 3 / 4, x, device.displayHeight / 3, 25)
        find("Timer App")
    }

    @Test fun sampleWorkspaceOpensRepositoryAndPreservesNavigationOnRecreate() {
        ActivityScenario.launch(MainActivity::class.java).use { activity ->
            val entry = device.wait(Until.findObject(By.text("Open sample workspace")), 10_000)
            entry?.click()
            repository().click()
            find("Bugs").let { bugs ->
                val tabs = device.findObjects(By.text("Bugs"))
                (tabs.maxByOrNull { it.visibleBounds.centerY() } ?: bugs).click()
            }
            find("New bug")
            activity.recreate()
            find("New bug")
            find("New bug").click()
            find("Medium")
            requireNotNull(device.wait(Until.findObject(By.desc("Close editor")), 8_000)).click()
            find("New bug")
            requireNotNull(device.wait(Until.findObject(By.desc("Back to repositories")), 8_000)).click()
            repository()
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
