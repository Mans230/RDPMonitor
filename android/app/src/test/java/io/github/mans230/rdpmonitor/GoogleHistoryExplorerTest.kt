package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

class GoogleHistoryExplorerTest {
    @Test fun strictUtcInputAndRelayClock() {
        val now = 1700000000L
        assertEquals(now, historyTarget("2023-11-14 22:13:20", now))
        assertEquals(1L, historyTarget("1970-01-01 00:00:01", now))
        for (invalid in listOf("1970-01-01 00:00:00", "2023-11-14 22:13:21", "2023-11-14 24:00:00",
            "2023-02-29 12:00:00", "2022-01-01 00:00", "not a date")) {
            assertNull(historyTarget(invalid, now))
        }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h800dp-mdpi")
class GoogleHistoryExplorerJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val selections = mutableListOf<Long?>()

    private fun start(body: String?) {
        val data = body?.let { Json.parseToJsonElement(it).jsonObject }
        ui.setContent {
            RdpTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    GoogleHistoryExplorer(data) { selections.add(it) }
                }
            }
        }
    }

    private fun find(text: String) = ui.onNodeWithText(text).performScrollTo()

    @Test fun navigationUsesRealNeighborsEvenAcrossAGap() {
        start("""{"now":1700000000,"at":1699999000,"snapshot":null,"previous":1699998000,"next":1699999900}""")
        find("No stored reading in the 10 seconds ending here.").assertIsDisplayed()
        find("Earlier").performClick()
        find("Later").performClick()
        find("Latest").performClick()
        find("1 day back").performClick()
        find("Choose date and time").performClick()
        ui.onNode(hasSetTextAction()).performTextReplacement("2024-01-01 00:00:00")
        find("Go to time").assertIsNotEnabled()
        ui.onNode(hasSetTextAction()).performTextReplacement("2023-11-14 22:13:20")
        find("Go to time").performClick()
        ui.runOnIdle {
            assertEquals(listOf(1699998000L, 1699999900L, null, 1699912600L, 1700000000L), selections)
        }
    }

    @Test fun showsSeparateBaselinesAndAnonymousDurations() {
        start("""{"now":1700000000,"at":null,
          "snapshot":{"ts":1700000000,"cpu":0,"ram":42,"disk":null,"uptime_s":70,
             "rdp":{"ts":1699999999,"active":[[70,0]],"disconnected":[[12,1]]}},
          "baselines":{"hour":{"cpu":{"mean":10.5,"samples":2}},"weekday":{"cpu":{"mean":8,"samples":3}}},
          "sessions":{"since":1699990000,"peak":2,"observed_s":80,"active_s":82,"disconnects":1}}""")
        find("CPU · 0%").assertIsDisplayed()
        find("Fullest disk · unknown").assertIsDisplayed()
        find("22:00 UTC average · 10.5% (2)").assertIsDisplayed()
        find("Tuesday average · 8% (3)").assertIsDisplayed()
        find("1 active · 1 disconnected").assertIsDisplayed()
        find("Show anonymous sessions").performClick()
        find("Active 1 · 1 min 10 s active · 0 disconnects").assertIsDisplayed()
        find("Disconnected 1 · 12 s active · 1 disconnect").assertIsDisplayed()
        find("Peak concurrent sessions · 2").assertIsDisplayed()
        find("Combined active time · 1 min 22 s").assertIsDisplayed()
        find("Observed disconnects · 1").assertIsDisplayed()
    }

    @Test fun malformedReadingsNeverBecomeZeroOrArbitraryLabels() {
        start("""{"now":1700000000,"snapshot":{"ts":1700000000,"cpu":"0","disk":101,
            "rdp":{"ts":1700000000,"active":[["private",0]],"disconnected":[]}},
            "sessions":{"peak":99,"disconnects":0}}""")
        find("CPU · unknown").assertIsDisplayed()
        find("No RDP observation for this reading.").assertIsDisplayed()
        ui.onNodeWithText("private", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Observed disconnects", substring = true).assertDoesNotExist()
    }

    @Test fun absentHistoryShowsUnavailable() {
        start(null)
        ui.onNodeWithText("History unavailable.").assertIsDisplayed()
    }
}
