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
class GoogleTeamJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun start(call: suspend (JsonObject?) -> JsonObject) {
        ui.setContent {
            RdpTheme {
                var message by remember { mutableStateOf<String?>(null) }
                if (message == null) GoogleTeamPage(call, expired = { message = "Expired" }, back = { message = "Back" })
                else Text(message.orEmpty())
            }
        }
    }

    private fun shared(text: String): SemanticsNodeInteraction {
        ui.onNodeWithTag("team-shared").performScrollToNode(hasText(text))
        return ui.onNodeWithText(text)
    }

    @Test fun viewerCanReadButCannotAcknowledge() {
        start { require(it == null); teamFixture() }
        shared("High CPU").assertIsDisplayed()
        ui.onNodeWithText("Acknowledge").assertDoesNotExist()
        ui.onNodeWithText("Office").assertDoesNotExist()
    }

    @Test fun revokedResponderRefreshesWithoutRetry() {
        val writes = mutableListOf<JsonObject>()
        start { body ->
            if (body != null) {
                writes.add(body)
                throw Rejected(404)
            }
            if (writes.isEmpty()) teamFixture("responder") else JsonObject(
                teamFixture() + mapOf("machines" to JsonArray(emptyList()), "incidents" to JsonArray(emptyList())))
        }
        shared("Acknowledge").performClick()
        shared("No VMs shared with you.").assertIsDisplayed()
        ui.onNodeWithText("High CPU").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(teamAction("ack") { put("grant", teamFixtureId); put("incident", 4000000000L) }, writes.single())
        }
    }

    @Test fun explicitReviewBeforeGrant() {
        val writes = mutableListOf<JsonObject>()
        start { body ->
            if (body == null) teamFixture() else {
                writes.add(body)
                if (body["action"] == JsonPrimitive("review")) buildJsonObject {
                    put("review", "b".repeat(32))
                    put("reference", "0101FFAA")
                    put("vm", "a".repeat(32))
                    put("role", "viewer")
                    put("expires", 1800000300)
                } else buildJsonObject { put("ok", true) }
            }
        }
        ui.onNodeWithText("Manage access").performClick()
        ui.onNodeWithText("Choose VM").performClick()
        ui.onNodeWithText("Office · aaaaaaaa").performClick()
        ui.onNodeWithText("Join code").performTextInput("abcd 2345 efgh 6722")
        ui.onNodeWithTag("team-manage").performScrollToNode(hasText("Review access"))
        ui.onNodeWithText("Review access").performClick()
        ui.onNodeWithText("0101FFAA", substring = true).assertIsDisplayed()
        ui.runOnIdle { assertEquals(JsonPrimitive("ABCD2345EFGH6722"), writes.single()["code"]) }
        ui.onNodeWithText("Grant access").performClick()
        ui.onNodeWithText("Access granted.").assertIsDisplayed()
        ui.runOnIdle { assertEquals(teamAction("confirm") { put("review", "b".repeat(32)) }, writes.last()) }
    }

    @Test fun sessionExpiryClearsSharedData() {
        start { if (it == null) teamFixture() else throw Rejected(403) }
        shared("Get join code").performClick()
        ui.onNodeWithText("Expired").assertIsDisplayed()
        ui.onNodeWithText("Front desk").assertDoesNotExist()
    }
}
