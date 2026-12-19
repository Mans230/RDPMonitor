package io.github.mans230.rdpmonitor

import android.content.Context
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import java.time.Instant
import org.junit.After
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
class GooglePrivacyJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val policy get() = ui.activity.getSharedPreferences("google_privacy", Context.MODE_PRIVATE)
    private val secrets get() = ui.activity.getSharedPreferences("encrypted_sessions", Context.MODE_PRIVATE)

    @After fun reset() {
        policy.edit().clear().commit()
        secrets.edit().clear().commit()
    }

    @Test fun optingInRemovesContentAndAReplacementSessionStillRequiresUnlock() {
        val token = mutableStateOf("fixture-a")
        var signedOut = false
        ui.setContent {
            RdpTheme {
                GooglePrivacyGate(token.value, { signedOut = true }) { Text("Private content") }
            }
        }
        ui.onNodeWithText("Private content").assertIsDisplayed()
        ui.runOnIdle { policy.edit().putBoolean("require_device_auth", true).commit() }
        ui.onNodeWithText("Private content").assertDoesNotExist()
        ui.onNodeWithText("RDPMonitor is locked").assertIsDisplayed()
        ui.runOnIdle {
            assertTrue((ui.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0)
            token.value = "fixture-b"
        }
        ui.onNodeWithText("Private content").assertDoesNotExist()
        ui.onNodeWithText("Sign out").performClick()
        ui.runOnIdle { assertTrue(signedOut) }
    }

    @Test fun blankCredentialsNeverMountPrivateContent() {
        var signedOut = false
        ui.setContent {
            GooglePrivacyGate(" ", { signedOut = true }) { Text("Private content") }
        }
        ui.onNodeWithText("Private content").assertDoesNotExist()
        ui.runOnIdle { assertTrue(signedOut) }
    }

    @Test fun offlineLogoutDropsEncryptedEntryAndLateHealthCannotRecreateIt() {
        policy.edit().putBoolean("require_device_auth", true).commit()
        secrets.edit().putString("google-offline-v1", "fixture-ciphertext").commit()
        val store = DeviceStore(ui.activity)
        store.saveGoogleAccess(null)
        assertFalse(secrets.contains("google-offline-v1"))
        assertTrue(googlePrivacyLocked(ui.activity))
        val body = healthFixture().replace("1700000000", Instant.now().epochSecond.toString())
        saveGoogleOffline(ui.activity, "old-session", decodeGoogleHealth(body))
        assertFalse(secrets.contains("google-offline-v1"))
        assertNull(readGoogleOffline(store, "old-session", Instant.now().epochSecond))
    }

    @Test fun sessionRemovalDropsPrivateLayoutAndReceiptsButKeepsDevicePreferences() {
        val context = ui.activity
        val token = "previous-session"
        val layout = GoogleWorkspaceStore(context, token)
        val saved = layout.load().copy(rows = 4)
        assertTrue(layout.save(saved))
        recordGoogleNotification(context, googlePushBinding(token), "opened", 1700000000L)
        policy.edit().putBoolean("require_device_auth", true).commit()
        saveGoogleDataSaver(context, true)
        try {
            DeviceStore(context).saveGoogleAccess(null)
            assertTrue(googleReceiptPreferences(context).all.isEmpty())
            assertTrue(context.getSharedPreferences("google-workspace-v1", Context.MODE_PRIVATE).all.isEmpty())
            assertFalse(layout.save(saved))
            assertTrue(googlePrivacyLocked(context))
            assertTrue(googleDataSaver(context))
        } finally {
            saveGoogleDataSaver(context, false)
        }
    }
}
