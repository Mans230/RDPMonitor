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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h720dp-mdpi")
class GoogleInsightsTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun show(body: String?) {
        val data = body?.let { Json.parseToJsonElement(it).jsonObject }
        ui.setContent {
            RdpTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { GoogleInsights(data) }
            }
        }
    }

    private fun visible(fragment: String) {
        ui.onNodeWithText(fragment, substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test fun explainsScoreMeasuredCoverageAndConditionalForecast() {
        show("""
            {"score":85,"reasons":["RAM at least 90% costs 15 points."],
             "uptime_pct":95,"observed_s":3600,"downtime_s":180,"unknown_s":45,
             "trends":{
               "cpu":{"rate_pph":36,"span_s":1800,"outlook":"estimated","eta_s":1200},
               "ram":{"outlook":"at_limit"},
               "disk":{"rate_pph":-1.5,"span_s":1800,"outlook":"no_rise"}}}
        """)
        visible("Health score 85 out of 100")
        visible("RAM at least 90% costs 15 points.")
        visible("95% reporting availability over 1 h measured.")
        visible("Reporting downtime 3 min. Unmeasured 45 s.")
        visible("CPU rose 36 percentage points per hour over 30 min.")
        visible("Could reach 90% in about 20 minutes if this rise continues.")
        visible("RAM · Usage is already at or above 90%.")
        visible("Fullest disk fell 1.5 percentage points per hour")
    }

    @Test fun malformedOrMissingDataCannotImplyHealthyOrPredictAnEta() {
        show("""
            {"score":"100","reasons":[null,{}, "Missing readings for RAM."],
             "uptime_pct":100,"observed_s":10,"downtime_s":50,"unknown_s":0,
             "trends":{
               "cpu":{"rate_pph":1,"span_s":600,"outlook":"estimated","eta_s":300},
               "ram":null,"disk":{"outlook":"unstable"}}}
        """)
        visible("Health score unavailable")
        visible("Missing readings for RAM.")
        visible("Reporting availability unknown.")
        visible("CPU trend unavailable.")
        visible("RAM trend unavailable.")
        visible("Too variable for an estimate.")
        ui.onNodeWithText("Could reach", substring = true).assertDoesNotExist()
    }

    @Test fun staleReadingKeepsEvidenceOfReportingDowntime() {
        show("""
            {"score":null,"reasons":["Waiting for a fresh reading."],
             "uptime_pct":0,"observed_s":120,"downtime_s":120,"unknown_s":60,"trends":{}}
        """)
        visible("Health score unavailable")
        visible("0% reporting availability over 2 min measured.")
        visible("Downtime starts after 90 seconds of silence.")
        visible("Waiting for fresh readings.")
    }

    @Test fun oldHostShowsNoExtraSection() {
        show(null)
        ui.onNodeWithText("Health score", substring = true).assertDoesNotExist()
        ui.onNodeWithText("Resource trends").assertDoesNotExist()
    }
}
