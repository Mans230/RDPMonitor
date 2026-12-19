package io.github.mans230.rdpmonitor

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Current native screenshots for the five supplied Doop screens; preview is explicitly labelled. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DoopDesignJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @org.junit.Before fun enterTools() = ui.enterPrivateTools()
    private val model get() = ViewModelProvider(ui.activity)[RdpViewModel::class.java]

    private fun capture(name: String) {
        ui.waitForIdle()
        ui.runOnIdle {
            val view = ui.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File("build/reports/app-journeys/$name.png").apply { parentFile!!.mkdirs() }
                .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }

    private fun tab(label: String) = ui.onNode(hasText(label) and hasClickAction() and
        hasAnyAncestor(hasTestTag("section-navigation")))

    private fun screens(width: Int) {
        ui.runOnIdle { model.preview() }
        listOf("dark", "light").forEachIndexed { index, theme ->
            tab("Overview").performClick()
            if (index == 1) ui.onNodeWithContentDescription("Toggle theme").performClick()
            listOf("Overview" to "Overview", "Bandwidth" to "Bandwidth", "Activity" to "Activity", "Manage" to "Server tools")
                .forEach { (label, title) ->
                    tab(label).performClick().assertIsSelected()
                    ui.onNodeWithTag("app-content").performScrollToIndex(0)
                    ui.onNodeWithTag("page-title-$title").assertExists()
                    ui.onNodeWithTag("section-navigation").assertIsDisplayed()
                    capture("$width-doop-${label.lowercase()}-$theme")
                    ui.runOnIdle { assertTrue(model.state.value.demo); assertFalse(model.state.value.administration) }
                }
        }
    }

    @Test fun approvedScreensAt390InBothThemes() = screens(390)
    @Test @Config(qualifiers = "w320dp-h740dp-mdpi") fun approvedScreensAt320InBothThemes() = screens(320)
    @Test @Config(qualifiers = "w768dp-h1024dp-mdpi") fun approvedScreensAt768InBothThemes() = screens(768)

    @Test fun connectRequestsAnExplicitScopeWithoutPerformingAServerOperation() {
        ui.onNodeWithText("Continue without Google").performClick()
        // A returning local workspace opens its saved-server directory first.
        if (ui.onAllNodesWithText("Add server").fetchSemanticsNodes().isNotEmpty()) ui.onNodeWithText("Add server").performClick()
        ui.onNodeWithContentDescription("Server name").performScrollTo().performTextInput("Studio rack")
        ui.onNodeWithContentDescription("Server address").performScrollTo().performTextInput("https://rack.fixture.ts.net")
        ui.onNodeWithText("Monitoring").assertIsSelected()
        ui.onNodeWithText("Check private connection").assertIsEnabled()
        capture("390-doop-connect-dark")
        ui.runOnIdle { assertFalse(model.state.value.connected); assertFalse(model.state.value.administration) }
    }

    @Test fun manageSearchHasAnEmptyStateAndClearingRestoresTheTools() {
        ui.runOnIdle { model.preview() }
        tab("Manage").performClick()
        ui.onNodeWithContentDescription("Search tools").performClick()
        ui.onNodeWithContentDescription("Search functions").performTextInput("missing-fixture-tool")
        ui.onNodeWithText("No matching tools.").assertExists()
        ui.onNodeWithText("Clear search").performClick()
        ui.onNodeWithTag("feature-Protection").assertExists()
        ui.runOnIdle { assertTrue(model.state.value.demo); assertFalse(model.state.value.administration) }
    }

    @Test fun closingSearchRestoresAllToolsAndFilesAreVisibleWithoutScrolling() {
        ui.runOnIdle { model.preview() }
        tab("Manage").performClick()
        ui.onNodeWithContentDescription("Search tools").performClick()
        ui.onNodeWithContentDescription("Search functions").performTextInput("upload")
        ui.onNodeWithTag("feature-Protection").assertDoesNotExist()
        ui.onNodeWithContentDescription("Search tools").performClick()
        ui.onNodeWithTag("feature-Protection").assertIsDisplayed()
        ui.onNodeWithText("Server files").assertIsDisplayed().performClick()
        ui.onNodeWithText("Connect to a real server to transfer files.").assertExists()
    }

    @Test fun historyBackReturnsToTheOverviewThatOpenedIt() {
        ui.runOnIdle { model.preview() }
        ui.onNodeWithTag("app-content").performScrollToNode(hasText("Resource history"))
        ui.onNodeWithText("Resource history").performClick()
        ui.onNodeWithTag("page-title-Resource history").assertExists()
        ui.onNodeWithContentDescription("Go back").performClick()
        tab("Overview").assertIsSelected()
        ui.onNodeWithTag("page-title-Overview").assertExists()
        ui.runOnIdle { assertEquals(Destination.Overview, model.state.value.destination) }
    }
}
