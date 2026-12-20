package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.runtime.CompositionLocalProvider
import io.github.mans230.rdpmonitor.ui.components.LocalMotionEnabled
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.core.model.ResourcePoint
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.feature.overview.ResourceHistory
import io.github.mans230.rdpmonitor.feature.overview.UsagePanel
import io.github.mans230.rdpmonitor.feature.overview.resourceHistoryWindows
import io.github.mans230.rdpmonitor.feature.overview.resourceWindowIsLive
import io.github.mans230.rdpmonitor.feature.overview.resourceWindowLabel
import io.github.mans230.rdpmonitor.ui.components.axisAgeLabel
import io.github.mans230.rdpmonitor.ui.components.chartAxisLabels
import io.github.mans230.rdpmonitor.ui.components.rememberChartShiftSeconds
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Live windows read the server's two-second sampler; only the 30 minute window is recorded. */
class ResourceHistoryWindowTest {
    @Test fun windowsAreCompactAndOnlyShortOnesAreLive() {
        assertEquals(listOf(30, 60, 300, 1_800, 86_400), resourceHistoryWindows)
        assertEquals(listOf("30 s", "1 min", "5 min", "30 min", "24 hr"), resourceHistoryWindows.map(::resourceWindowLabel))
        assertEquals(listOf(30, 60, 300), resourceHistoryWindows.filter(::resourceWindowIsLive))
    }

    @Test fun axisLabelsMatchTheWindowThatIsDrawn() {
        assertEquals(listOf("30 s ago", "15 s", "Now"), chartAxisLabels(30))
        assertEquals(listOf("1 min ago", "30 s", "Now"), chartAxisLabels(60))
        assertEquals(listOf("5 min ago", "2.5 min", "Now"), chartAxisLabels(300))
        assertEquals(listOf("30 min ago", "15 min", "Now"), chartAxisLabels(1_800))
        assertEquals(listOf("24 hr ago", "12 hr", "Now"), chartAxisLabels(86_400))
        assertEquals("Now", axisAgeLabel(0))
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ResourceHistoryScreenTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private val live = listOf(ResourcePoint(2, 10.0, 20.0), ResourcePoint(4, 12.0, 22.0), ResourcePoint(6, null, null))
    private val recorded = listOf(ResourcePoint(60, 5.0, 9.0), ResourcePoint(1_799, 7.0, 11.0))

    private fun snapshot(livePoints: List<ResourcePoint>) = Snapshot(host = "srv", cpu = 12.0, ram = 34.0, ramUsed = 2_147_483_648L,
        ramTotal = 4_294_967_296L, downloadBps = null, uploadBps = null, sessions = 1, disks = emptyList(),
        processes = emptyList(), history = recorded, capturedAt = 1_795_650_000_000L, liveHistory = livePoints)

    private fun page(livePoints: List<ResourcePoint>) {
        ui.setContent { RdpTheme { Column(Modifier.verticalScroll(rememberScrollState())) { ResourceHistory(snapshot(livePoints)) } } }
    }

    @Test fun summaryUpdatesRollTheWindowAndPreserveGaps() {
        val before = snapshot(listOf(ResourcePoint(59, 5.0, 7.0), ResourcePoint(0, 7.0, 8.0)))
        fun next(seconds: Long) = before.copy(liveHistory = emptyList(), capturedAt = before.capturedAt + seconds * 1000)
        val after = next(2).withOverviewSamples(before)
        assertEquals(listOf(2, 0), after.liveHistory.map { it.secondsAgo })
        assertEquals(after.liveHistory, next(2).withOverviewSamples(after).liveHistory)
        assertNull(next(15).withOverviewSamples(before).liveHistory[1].cpu)
        assertTrue(next(2).copy(host = "other").withOverviewSamples(before).liveHistory.isEmpty())
    }

    @Test fun chartSlidesOnNewSamplesAndSnapsAfterAnInterruption() {
        val timestamp = mutableStateOf(10_000L)
        val enabled = mutableStateOf(true)
        ui.setContent {
            CompositionLocalProvider(LocalMotionEnabled provides enabled.value) {
                val shift = rememberChartShiftSeconds(timestamp.value)
                androidx.compose.material3.Text(shift.value.toString(), Modifier.testTag("chart-shift"))
            }
        }
        fun rendered() = ui.onNodeWithTag("chart-shift").fetchSemanticsNode()
            .config[SemanticsProperties.Text].first().text.toFloat()
        ui.waitForIdle()
        assertEquals(0f, rendered(), 0f)
        ui.mainClock.autoAdvance = false
        try {
            ui.runOnIdle { timestamp.value += 2_000L }
            ui.mainClock.advanceTimeByFrame()
            val start = rendered()
            ui.mainClock.advanceTimeBy(100)
            val middle = rendered()
            assertTrue("Start: $start, middle: $middle", middle > 0f && middle < 2f)
            ui.mainClock.advanceTimeBy(400)
            assertEquals(0f, rendered(), 0f)
            ui.runOnIdle { timestamp.value += 20_000L }
            ui.mainClock.advanceTimeBy(100)
            assertEquals(0f, rendered(), 0f)
            ui.runOnIdle { enabled.value = false; timestamp.value += 2_000L }
            ui.mainClock.advanceTimeBy(100)
            assertEquals(0f, rendered(), 0f)
        } finally { ui.mainClock.autoAdvance = true }
    }

    @Test fun overviewFollowsNewSamplesAndKeepsRecordedHistorySeparate() {
        val sample = mutableStateOf(snapshot(emptyList()))
        ui.setContent { RdpTheme { UsagePanel(sample.value, demo = false, paused = sample.value.stale) } }
        ui.onNodeWithText("No live readings in the last minute.").assertIsDisplayed()
        ui.runOnIdle { sample.value = snapshot(live) }
        ui.onNodeWithText("1 min ago").assertIsDisplayed()
        ui.onNodeWithContentDescription("CPU and memory history", substring = true).assertExists()
        ui.onNodeWithText("RAM").performClick()
        ui.runOnIdle { sample.value = snapshot(live + ResourcePoint(0, 40.0, 52.0))
            .copy(capturedAt = sample.value.capturedAt + 2_000) }
        ui.onNodeWithContentDescription("Memory history", substring = true).assertExists()
        ui.runOnIdle { sample.value = sample.value.copy(stale = true) }
        ui.onNodeWithText("Last update").assertIsDisplayed()
        ui.onNodeWithText("Now").assertDoesNotExist()
        ui.onNodeWithText("30 min").performClick()
        ui.onNodeWithText("30 min ago").assertIsDisplayed()
        ui.onNodeWithText("24 hours").performClick()
        ui.onNodeWithText("24 hr ago").assertIsDisplayed()
    }

    @Test fun everyWindowDrawsItsOwnSourceAndAxis() {
        page(live)
        ui.onNodeWithText("30 min ago").assertIsDisplayed()
        ui.onNodeWithText("Two-second live readings").assertDoesNotExist()
        ui.onNodeWithText("30 s").performClick()
        ui.onNodeWithText("30 s ago").assertIsDisplayed()
        ui.onNodeWithText("30 min ago").assertDoesNotExist()
        ui.onNodeWithText("Two-second live readings · missing samples stay as gaps").assertExists()
        ui.onNodeWithText("5 min").performClick()
        ui.onNodeWithText("5 min ago").assertIsDisplayed()
        ui.onNodeWithText("2.5 min").assertIsDisplayed()
        ui.onNodeWithText("1 min").performClick()
        ui.onNodeWithText("1 min ago").assertIsDisplayed()
    }

    @Test fun aServerWithoutLiveReadingsKeepsTheShortWindowsHonestlyEmpty() {
        page(emptyList())
        ui.onNodeWithText("30 s").performClick()
        ui.onNodeWithText("This server does not report live readings.").assertIsDisplayed()
        ui.onNodeWithText("30 s ago").assertDoesNotExist()
        ui.onNodeWithText("5 min").performClick()
        ui.onNodeWithText("This server does not report live readings.").assertIsDisplayed()
        ui.onNodeWithText("30 min").performClick()
        ui.onNodeWithText("30 min ago").assertIsDisplayed()
        ui.onNodeWithText("This server does not report live readings.").assertDoesNotExist()
    }
}
