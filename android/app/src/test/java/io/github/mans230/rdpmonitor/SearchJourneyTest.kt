package io.github.mans230.rdpmonitor

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Looper
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import io.github.mans230.rdpmonitor.feature.search.SEARCH_DEBOUNCE_MILLIS
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.time.Duration

/** The real shell entry point, real debounce and the real local merge; no server or credentials. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class SearchJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @org.junit.Before fun enterTools() = ui.enterPrivateTools()
    private val model get() = ViewModelProvider(ui.activity)[RdpViewModel::class.java]

    private fun preview() { ui.runOnIdle { model.preview() }; ui.waitForIdle() }
    private fun screenshot(name: String) {
        ui.waitForIdle()
        lateinit var bitmap: Bitmap
        ui.runOnIdle {
            val view = ui.activity.window.decorView
            bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
        }
        val output = File("build/reports/search-journey/$name.png").apply { parentFile!!.mkdirs() }
        output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
    private fun openSearch() {
        ui.onNodeWithTag("shell-search").performClick()
        ui.waitForIdle()
        ui.onNodeWithTag("search-field").assertIsDisplayed()
    }
    private fun type(text: String) {
        ui.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("search-field"))).performTextClearance()
        ui.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("search-field"))).performTextInput(text)
    }
    /** The debounce is a real main-thread delay; advance Robolectric's clock instead of sleeping. */
    private fun finishDebounce() {
        ui.waitForIdle()
        Shadows.shadowOf(Looper.getMainLooper()).idleFor(Duration.ofMillis(SEARCH_DEBOUNCE_MILLIS + 100))
        ui.waitForIdle()
    }

    @Test fun searchIsReachableFromTheShellAndFindsSampleProcessesAndApps() {
        preview()
        openSearch()
        type("python")
        finishDebounce()
        ui.waitUntil(3_000) { model.search.value.results != null && model.search.value.loading.not() }
        assertTrue(model.search.value.results!!.groups.any { it.kind == io.github.mans230.rdpmonitor.core.model.SearchKind.Process })
        ui.onNodeWithText("Processes").assertExists()
        assertTrue(ui.onAllNodesWithText("pythonw.exe").fetchSemanticsNodes().isNotEmpty())
        screenshot("search-results")
    }

    @Test fun tooShortQueryExplainsItselfAndNeverCallsTheServer() {
        preview()
        openSearch()
        type("p")
        ui.waitForIdle()
        ui.onNodeWithText("Type at least 2 characters to search.").assertIsDisplayed()
        assertTrue(model.search.value.results == null)
        assertEquals(false, model.search.value.loading)
    }

    @Test fun recentSearchesStayLocalAndReappearWhenTheBoxIsCleared() {
        preview()
        openSearch()
        type("python")
        finishDebounce()
        ui.waitUntil(3_000) { model.search.value.results != null }
        ui.runOnIdle { model.closeSearch() }
        ui.runOnIdle { model.openSearch() }
        ui.onNodeWithText("Clear").performClick()
        ui.waitForIdle()
        ui.onNodeWithTag("app-content").performScrollToNode(hasText("Recent searches"))
        ui.onNodeWithText("Recent searches").assertIsDisplayed()
        ui.onNodeWithTag("recent-search-0").assertIsDisplayed()
        ui.onNodeWithTag("recent-search-0").assert(hasText("python"))
    }

    @Test fun aProcessRowOpensTheRealProcessDetail() {
        preview()
        openSearch()
        type("python")
        finishDebounce()
        ui.waitUntil(3_000) { model.search.value.results != null }
        ui.onNodeWithTag("app-content").performScrollToNode(hasTestTag("search-hit-process-0"))
        ui.onNodeWithTag("search-hit-process-0").performClick()
        ui.waitForIdle()
        assertEquals(false, model.search.value.open)
        ui.onNodeWithText("Process ID").assertIsDisplayed()
        ui.onNodeWithTag("section-navigation").assertIsDisplayed()
    }

    @Test fun closingSearchReturnsToTheShellAndKeepsTheQuery() {
        preview()
        openSearch()
        type("svchost")
        finishDebounce()
        ui.runOnIdle { model.closeSearch() }
        ui.onNodeWithTag("section-navigation").assertIsDisplayed()
        ui.runOnIdle { model.openSearch() }
        ui.waitForIdle()
        assertTrue(model.search.value.query == "svchost")
        ui.onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag("search-field")))
            .assert(hasText("svchost"))
    }
}
