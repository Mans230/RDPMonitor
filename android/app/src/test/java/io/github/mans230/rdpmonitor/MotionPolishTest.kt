package io.github.mans230.rdpmonitor

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.ui.EntryPage
import io.github.mans230.rdpmonitor.ui.components.AnimatedReading
import io.github.mans230.rdpmonitor.ui.components.LoadingSkeleton
import io.github.mans230.rdpmonitor.ui.components.LocalMotionEnabled
import io.github.mans230.rdpmonitor.ui.components.staggered
import io.github.mans230.rdpmonitor.ui.pageOrdinal
import io.github.mans230.rdpmonitor.ui.theme.Ground
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import io.github.mans230.rdpmonitor.ui.theme.ReadingStyle
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MotionPolishTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun tabsPushesAndBackHaveOneForwardOrder() {
        assertEquals(0, pageOrdinal(null, Destination.Overview, workspace = false))
        assertEquals(1, pageOrdinal(null, Destination.Bandwidth, workspace = false))
        assertEquals(2, pageOrdinal(null, Destination.Activity, workspace = false))
        assertEquals(3, pageOrdinal(null, Destination.More, workspace = false))
        assertEquals(4, pageOrdinal(null, Destination.Files, workspace = false))
        assertEquals(5, pageOrdinal("Backups", Destination.More, workspace = false))
        assertEquals(4, pageOrdinal(null, Destination.More, workspace = true))
        assertEquals(listOf(EntryPage.Welcome, EntryPage.Servers, EntryPage.Account, EntryPage.Connection), EntryPage.entries.toList())
    }

    @Test fun readingsEaseBetweenSamplesAndSnapWithReducedMotion() {
        var value by mutableStateOf("10.0%")
        ui.setContent { RdpTheme { CompositionLocalProvider(LocalMotionEnabled provides true) {
            AnimatedReading(value, modifier = Modifier.testTag("reading"), style = ReadingStyle)
        } } }
        ui.onNodeWithTag("reading").assertTextEquals("10.0%")
        ui.mainClock.autoAdvance = false
        ui.runOnUiThread { value = "20.0%" }
        val seen = mutableSetOf<String>()
        repeat(40) {
            ui.mainClock.advanceTimeByFrame()
            seen += ui.onNodeWithTag("reading").fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].first().text
        }
        assertTrue("Expected an eased intermediate value, saw $seen", seen.any { it != "10.0%" && it != "20.0%" })
        repeat(40) { ui.mainClock.advanceTimeByFrame() }
        ui.onNodeWithTag("reading").assertTextEquals("20.0%")

        ui.mainClock.autoAdvance = true
    }

    @Test fun reducedMotionSnapsReadingImmediately() {
        ui.setContent { RdpTheme { CompositionLocalProvider(LocalMotionEnabled provides false) {
            AnimatedReading("40.0%", modifier = Modifier.testTag("instant"), style = ReadingStyle)
        } } }
        ui.onNodeWithTag("instant").assertTextEquals("40.0%")
    }

    @Test fun loadingPlaceholderIsASemanticSkeletonNotALine() {
        ui.setContent { RdpTheme { Surface(color = Ground) {
            Column(Modifier.padding(20.dp)) { LoadingSkeleton() }
        } } }
        ui.onNodeWithTag("loading-skeleton").assertExists()
        ui.onNodeWithContentDescription("Loading").assertExists()
        ui.runOnIdle {
            val view = ui.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File("build/reports/app-journeys/390-loading-skeleton.png").apply { parentFile!!.mkdirs() }
                .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    @Test @Config(qualifiers = "w320dp-h740dp-mdpi") fun compactHeaderAt200PercentKeepsSelectorAndRefresh() {
        ui.setContent { RdpTheme { CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
            androidx.compose.foundation.layout.Column {
                io.github.mans230.rdpmonitor.ui.components.ShellTopBar("Mans", "Connected", "", onServers = {}, onBack = {},
                    onRefresh = {})
            }
        } } }
        ui.onNodeWithTag("shell-overflow").assertIsDisplayed()
        ui.onNodeWithTag("shell-refresh").assertIsDisplayed()
        val selector = ui.onNodeWithTag("shell-server").fetchSemanticsNode().boundsInRoot
        assertTrue("The server selector collapsed to ${selector.width}px", selector.width >= 100f)
    }

    @Test @Config(qualifiers = "w320dp-h740dp-mdpi") fun staggeredRowsKeepContentVisibleAtLargeText() {
        ui.setContent { RdpTheme { CompositionLocalProvider(LocalDensity provides Density(1f, 2f)) {
            Column(Modifier.staggered(0)) { LoadingSkeleton() }
        } } }
        ui.onNodeWithTag("loading-skeleton").assertExists()
    }
}
