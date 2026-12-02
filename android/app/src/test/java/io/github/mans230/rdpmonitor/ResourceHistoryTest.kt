package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.core.model.ResourcePoint
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.feature.overview.ResourceHistory
import io.github.mans230.rdpmonitor.feature.overview.resourceHistoryWindows
import io.github.mans230.rdpmonitor.feature.overview.resourceWindowIsLive
import io.github.mans230.rdpmonitor.feature.overview.resourceWindowLabel
import io.github.mans230.rdpmonitor.ui.components.axisAgeLabel
import io.github.mans230.rdpmonitor.ui.components.chartAxisLabels
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Live windows read the server's two-second sampler; recorded windows cover its three-day retention. */
class ResourceHistoryWindowTest {
    @Test fun windowsAreCompactAndOnlyShortOnesAreLive() {
        assertEquals(listOf(30, 60, 300, 3_600, 21_600, 86_400, 259_200), resourceHistoryWindows)
        assertEquals(listOf("30 s", "1 min", "5 min", "1 hr", "6 hr", "24 hr", "72 hr"),
            resourceHistoryWindows.map(::resourceWindowLabel))
        assertEquals(listOf(30, 60, 300), resourceHistoryWindows.filter(::resourceWindowIsLive))
    }

    @Test fun axisLabelsMatchTheWindowThatIsDrawn() {
        assertEquals(listOf("30 s ago", "15 s", "Now"), chartAxisLabels(30))
        assertEquals(listOf("1 min ago", "30 s", "Now"), chartAxisLabels(60))
        assertEquals(listOf("5 min ago", "2.5 min", "Now"), chartAxisLabels(300))
        assertEquals(listOf("30 min ago", "15 min", "Now"), chartAxisLabels(1_800))
        assertEquals(listOf("1 hr ago", "30 min", "Now"), chartAxisLabels(3_600))
        assertEquals(listOf("6 hr ago", "3 hr", "Now"), chartAxisLabels(21_600))
        assertEquals(listOf("24 hr ago", "12 hr", "Now"), chartAxisLabels(86_400))
        assertEquals(listOf("72 hr ago", "36 hr", "Now"), chartAxisLabels(259_200))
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

    @Test fun everyWindowDrawsItsOwnSourceAndAxis() {
        page(live)
        ui.onNodeWithText("24 hr ago").assertIsDisplayed()
        ui.onNodeWithText("Two-second live readings").assertDoesNotExist()
        ui.onNodeWithText("30 s").performClick()
        ui.onNodeWithText("30 s ago").assertIsDisplayed()
        ui.onNodeWithText("24 hr ago").assertDoesNotExist()
        ui.onNodeWithText("Two-second live readings · missing samples stay as gaps").assertExists()
        ui.onNodeWithText("5 min").performClick()
        ui.onNodeWithText("5 min ago").assertIsDisplayed()
        ui.onNodeWithText("2.5 min").assertIsDisplayed()
        ui.onNodeWithText("1 min").performClick()
        ui.onNodeWithText("1 min ago").assertIsDisplayed()
        ui.onNodeWithText("72 hr").performClick()
        ui.onNodeWithText("72 hr ago").assertIsDisplayed()
        ui.onNodeWithText("36 hr").assertIsDisplayed()
    }

    @Test fun aServerWithoutLiveReadingsKeepsTheShortWindowsHonestlyEmpty() {
        page(emptyList())
        ui.onNodeWithText("30 s").performClick()
        ui.onNodeWithText("This server does not report live readings.").assertIsDisplayed()
        ui.onNodeWithText("30 s ago").assertDoesNotExist()
        ui.onNodeWithText("5 min").performClick()
        ui.onNodeWithText("This server does not report live readings.").assertIsDisplayed()
        ui.onNodeWithText("1 hr").performClick()
        ui.onNodeWithText("1 hr ago").assertIsDisplayed()
        ui.onNodeWithText("This server does not report live readings.").assertDoesNotExist()
    }
}
