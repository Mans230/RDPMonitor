package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
class GoogleConnectionJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun liveDeviceReceiptsAreSeparateFromSelectedVmServerOutcomes() {
        val token = "synthetic-session"
        val binding = googlePushBinding(token)
        val health = decodeGoogleHealth(healthFixture().replace("\"kind\":\"disk\"",
            "\"kind\":\"disk\",\"delivery\":\"accepted\""))
        ui.setContent {
            RdpTheme {
                var open by remember { mutableStateOf(true) }
                if (open) GoogleNotificationCenter(health, token, "local") { open = false }
                else Text("Returned")
            }
        }
        ui.onNodeWithText("No alerts received here this session.").assertIsDisplayed()
        ui.runOnIdle { recordGoogleNotification(ui.activity, binding, "opened", 1699999900L) }
        ui.onNodeWithText("Incident opened").assertIsDisplayed()
        ui.onNodeWithText("Disk full").assertDoesNotExist()
        ui.onNodeWithText("Server status").performClick()
        ui.onNodeWithText("Disk full").assertIsDisplayed()
        ui.onNodeWithText("Accepted by push provider").assertIsDisplayed()
        ui.onNodeWithText("Publisher late").assertDoesNotExist()
        ui.onNodeWithText("Incident opened").assertDoesNotExist()
        ui.onNodeWithText("Received here").performClick()
        ui.onNodeWithText("Incident opened").assertIsDisplayed()
        ui.runOnIdle { clearGoogleNotifications(ui.activity) }
        ui.onNodeWithText("No alerts received here this session.").assertIsDisplayed()
        ui.onNodeWithText("Back").performClick()
        ui.onNodeWithText("Returned").assertIsDisplayed()
    }

    @Test fun changingSessionsDropsLocalRowsWithoutWaitingForAnotherPush() {
        val token = mutableStateOf("synthetic-session")
        val health = decodeGoogleHealth(healthFixture())
        recordGoogleNotification(ui.activity, googlePushBinding(token.value), "resolved", 1699999999L)
        ui.setContent { RdpTheme { GoogleNotificationCenter(health, token.value, null) {} } }
        ui.onNodeWithText("Incident resolved").assertIsDisplayed()
        ui.runOnIdle { token.value = "synthetic-other" }
        ui.onNodeWithText("Incident resolved").assertDoesNotExist()
        ui.onNodeWithText("No alerts received here this session.").assertIsDisplayed()
    }

    @Test fun settingsExposeMeasuredResponseAndAControllablePersistentSwitch() {
        val context = ui.activity.applicationContext
        val latency = mutableStateOf<Long?>(null)
        ui.setContent {
            RdpTheme {
                var saver by remember { mutableStateOf(googleDataSaver(context)) }
                GoogleConnectionSettings(latency.value, saver) {
                    saveGoogleDataSaver(context, it)
                    saver = it
                }
            }
        }
        ui.onNodeWithText("No response time available").assertIsDisplayed()
        ui.onNodeWithText("Data saver").assertIsOff().performClick()
        ui.onNodeWithText("Data saver").assertIsOn()
        ui.runOnIdle {
            assertTrue(googleDataSaver(context))
            latency.value = 137
        }
        ui.onNodeWithText("Fast · 137 ms").assertIsDisplayed()
        ui.onNodeWithText("Data saver").performClick()
        ui.runOnIdle { assertFalse(googleDataSaver(context)) }
    }
}
