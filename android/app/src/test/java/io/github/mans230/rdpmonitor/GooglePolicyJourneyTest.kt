package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
class GooglePolicyJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun start(request: suspend (JsonObject) -> JsonObject) {
        ui.setContent {
            RdpTheme {
                var screen by remember { mutableStateOf("Editor") }
                if (screen == "Editor") GooglePolicyEditor("local", request,
                    expired = { screen = "Expired" }, back = { screen = "Back to fleet" })
                else Text(screen)
            }
        }
    }

    private fun tap(text: String) = ui.onNodeWithText(text).performScrollTo().performClick()

    @Test fun previewIsLocalAndConflictDoesNotRetryOrLoseTheDraft() {
        val requests = mutableListOf<JsonObject>()
        start { body ->
            requests.add(body)
            if ("base" in body) throw Rejected(409)
            policyFixture()
        }
        tap("Rules")
        tap("Add CPU rule")
        ui.onNodeWithText("Opens a warning incident.").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { assertEquals(1, requests.size) }
        ui.onNodeWithText("Save").performClick()
        ui.onNodeWithText("Another device saved", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Remove rule").performScrollTo().assertIsDisplayed()
        ui.runOnIdle {
            assertEquals(2, requests.size)
            val rules = requests.last().getValue("policy").jsonObject.getValue("rules").jsonObject
            assertEquals(setOf("cpu", "ram"), rules.keys)
        }
    }

    @Test fun restoringReviewedSettingsNeedsConfirmationAndExpiryReturnsToLogin() {
        val writes = mutableListOf<JsonObject>()
        start { body ->
            if ("base" in body) {
                writes.add(body)
                throw Rejected(403)
            }
            policyFixture()
        }
        tap("Versions")
        ui.onNodeWithText("Original defaults").performScrollTo().assertIsDisplayed()
        tap("Restore version 0")
        ui.onNodeWithText("Cancel").performClick()
        ui.runOnIdle { assertTrue(writes.isEmpty()) }
        tap("Restore version 0")
        ui.onNodeWithText("Confirm restore").performClick()
        ui.onNodeWithText("Expired").assertIsDisplayed()
        ui.runOnIdle { assertEquals(listOf(policyRequest("local", base = 1, restore = 0)), writes) }
    }
}
