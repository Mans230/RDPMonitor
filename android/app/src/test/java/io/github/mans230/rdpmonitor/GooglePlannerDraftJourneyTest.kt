package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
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
class GooglePlannerDraftJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun changingHealthAndAConflictingSaveKeepTheDraftUntilExplicitDiscard() {
        val health = mutableStateOf(decodeGoogleHealth(healthFixture()))
        val row = PlannerVm("local", 4, "USD", null, null, null, emptyMap())
        val report = Json.encodeToJsonElement(PlannerReport(1700000000, listOf(row), emptyMap())).jsonObject
        val requests = mutableListOf<JsonObject?>()
        var left = false
        ui.setContent {
            RdpTheme {
                GooglePlannerPage(health.value, request = { body ->
                    requests.add(body)
                    if (body != null) throw Rejected(409)
                    report
                }, expired = { error("Unexpected expiry") }, back = { left = true })
            }
        }
        ui.onNodeWithText("Subscription").performScrollTo().performTextReplacement("12.34")
        ui.runOnIdle { health.value = health.value.copy(now = health.value.now + 60) }
        ui.onNodeWithText("Unsaved changes", substring = true).assertExists()
        ui.onNodeWithText("Save").performClick()
        ui.onNodeWithText("Another device saved changes", substring = true).assertExists()
        ui.onNodeWithText("Reload plans").performClick()
        ui.onNodeWithText("Keep editing").performClick()
        ui.onNodeWithText("12.34").assertExists()
        ui.runOnIdle {
            assertEquals(2, requests.size)
            assertNull(requests.first())
            assertEquals(row.draft().copy(subscription = "12.34").request(row), requests.last())
            assertFalse(left)
        }
        ui.onNodeWithText("Back").performClick()
        ui.onNodeWithText("Discard").performClick()
        ui.runOnIdle { assertTrue(left) }
    }
}
