package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.lifecycle.ViewModelProvider
import io.github.mans230.rdpmonitor.feature.more.Feature
import io.github.mans230.rdpmonitor.feature.more.MoreScreen
import io.github.mans230.rdpmonitor.feature.more.ToolCatalog
import io.github.mans230.rdpmonitor.feature.more.requiresAdministration
import io.github.mans230.rdpmonitor.feature.more.banDuration
import io.github.mans230.rdpmonitor.feature.more.failedLoginCard
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.sectionDocumentPaths
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The shared shell header is one compact row with one named refresh affordance. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShellHeaderTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun header(onBack: (() -> Unit)? = null, name: String? = "Mans", onRefresh: (() -> Unit)? = {}) {
        ui.setContent { RdpTheme { Column {
            ShellTopBar(name, "Connected", "Connected · 2:29 AM", onServers = {}, onBack = onBack, onRefresh = onRefresh)
        } } }
    }
    private fun bounds(tag: String) = ui.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot

    @Test fun theHeaderKeepsSelectorStateAndAppearanceInOneCompactRow() {
        header()
        val bar = bounds("shell-top-bar")
        check(bar.height <= 64f) { "The shared header is no longer one compact row: ${bar.height}px tall." }
        val tops = listOf("shell-server", "shell-theme", "shell-refresh").map { bounds(it).top }
        check(tops.max() - tops.min() <= 4f) { "Header controls left a single row: $tops" }
        ui.onNodeWithTag("shell-server").assertIsDisplayed()
        // The selector carries the connection state and the newest sample time, not a second row.
        ui.onNode(hasText("Connected · 2:29 AM") and hasAnyAncestor(hasTestTag("shell-top-bar"))).assertIsDisplayed()
    }

    @Test fun theHeaderExposesExactlyOneNamedRefreshAffordance() {
        var refreshed = 0
        header(onRefresh = { refreshed++ })
        ui.onAllNodes(hasContentDescription("Refresh", substring = true)).assertCountEquals(1)
        ui.onNodeWithContentDescription("Refresh readings").assertIsDisplayed()
        ui.onNodeWithTag("shell-refresh").performClick()
        ui.runOnIdle { assertEquals(1, refreshed) }
    }

    @Test @Config(qualifiers = "w320dp-h740dp-mdpi") fun narrowLargeTextHeaderStaysReachableInOneRow() {
        var served = 0
        ui.setContent { RdpTheme { CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) { Column {
            ShellTopBar("Mans", "Connected", "Connected", onServers = { served++ }, onBack = { }, onRefresh = { })
        } } } }
        ui.onNodeWithContentDescription("Server connections").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(1, served) }
        ui.onNodeWithTag("shell-appearance").assertDoesNotExist()
        check(bounds("shell-server").width >= 100f) { "Secondary controls crowded out the server selector" }
        val tops = listOf("shell-back", "shell-server", "shell-theme", "shell-refresh").map { bounds(it).top }
        check(tops.max() - tops.min() <= 6f) { "Header controls wrapped instead of staying in one row: $tops" }
        listOf("shell-back", "shell-server", "shell-theme", "shell-refresh").forEach { tag ->
            val area = bounds(tag)
            check(area.height >= 44f && area.width >= 44f) { "$tag is below the 44dp touch area: $area" }
        }
    }

    @Test fun oneHeaderRefreshReloadsTheDocumentsEachPageOwns() {
        // Administration sections refresh the full catalog; monitoring refreshes only read-allowed documents.
        assertEquals(listOf("/api/security", "/api/rdp", "/api/traps"), sectionDocumentPaths(Feature.Protection, Destination.More, administration = true))
        assertEquals(listOf("/api/backup", "/api/setup", "/api/setup/jobs"), sectionDocumentPaths(Feature.Backups, Destination.More, administration = true))
        assertEquals(listOf("/api/settings"), sectionDocumentPaths(Feature.Settings, Destination.More, administration = true))
        assertTrue(sectionDocumentPaths(Feature.Processes, Destination.More, administration = true).isEmpty())
        assertTrue(sectionDocumentPaths(Feature.Protection, Destination.More, administration = false).isEmpty())
        assertEquals(listOf("/api/docs"), sectionDocumentPaths(Feature.Reference, Destination.More, administration = false))
        assertEquals(listOf("/api/disk/processes"), sectionDocumentPaths(null, Destination.Disk, administration = false))
        // Every administration section page is refreshed from the same document list the page itself loads.
        Feature.entries.forEach { feature ->
            assertEquals(ToolCatalog.documentsFor(feature, administration = true).map { it.second }, sectionDocumentPaths(feature, Destination.More, administration = true))
            assertEquals(ToolCatalog.documentsFor(feature, administration = false).map { it.second }, sectionDocumentPaths(feature, Destination.More, administration = false))
        }
        assertEquals(listOf("/api/backup", "/api/sysinfo"), sectionDocumentPaths(null, Destination.Overview, administration = true))
        assertTrue(sectionDocumentPaths(null, Destination.Overview, administration = false).isEmpty())
        assertEquals(listOf("/api/audit", "/api/usage"), sectionDocumentPaths(null, Destination.Activity, administration = true))
        assertTrue(sectionDocumentPaths(null, Destination.Activity, administration = false).isEmpty())
        assertEquals(listOf("/api/bandwidth/usage", "/api/bandwidth/connections"), sectionDocumentPaths(null, Destination.Bandwidth, administration = true))
        assertEquals(listOf("/api/bandwidth/usage"), sectionDocumentPaths(null, Destination.Bandwidth, administration = false))
        // The file page keeps its own folder reload and the tools directory owns no server document.
        assertTrue(sectionDocumentPaths(null, Destination.Files, administration = true).isEmpty())
        assertTrue(sectionDocumentPaths(null, Destination.More, administration = true).isEmpty())
    }

    @Test fun connectionStateWordingIsExclusiveAndLeadsTheCaption() {
        assertEquals("Sample data", serverStatus(demo = true, connected = false, readingsStale = false, readingsPaused = false))
        assertEquals("Stale", serverStatus(demo = false, connected = true, readingsStale = true, readingsPaused = true))
        assertEquals("Readings paused", serverStatus(demo = false, connected = true, readingsStale = false, readingsPaused = true))
        assertEquals("Connected", serverStatus(demo = false, connected = true, readingsStale = false, readingsPaused = false))
        assertEquals("Disconnected", serverStatus(demo = false, connected = false, readingsStale = false, readingsPaused = false))
        assertEquals("Connected", serverCaption("Connected", null))
        val captioned = serverCaption("Connected", 1_795_650_000_000L)
        assertTrue(captioned.startsWith("Connected · "))
        assertTrue(captioned.length > "Connected".length)
    }

    @Test fun failedLoginProtectionUsesReportedValuesOnly() {
        val reported = Json.parseToJsonElement("""{"failed_login_policy":{"enabled":true,"attempts":5,"window_minutes":15,"ban_minutes":60,"automatic_bans":[{"ip":"203.0.113.7","expires_at":1795650000}]}}""").jsonObject
        val card = failedLoginCard(reported)!!
        assertEquals("Failed-login protection", card.title)
        assertEquals("Enabled", card.fields.first { it.label == "Automatic bans" }.value)
        assertEquals("5", card.fields.first { it.label == "Failed sign-ins before a ban" }.value)
        assertEquals("15", card.fields.first { it.label == "Attempt window (minutes)" }.value)
        assertEquals("1 hour", card.fields.first { it.label == "Automatic ban duration" }.value)
        assertEquals("1", card.fields.first { it.label == "Active automatic bans" }.value)
        assertTrue(card.fields.last { it.label == "Active ban" }.value.startsWith("203.0.113.7"))
        assertEquals("1 minute", banDuration(1L))
        assertEquals("2 hours", banDuration(120L))
        assertEquals("Permanent", banDuration(0L))
        assertEquals("Unavailable", banDuration(null))
        val permanent = failedLoginCard(Json.parseToJsonElement("""{"failed_login_policy":{"enabled":false,"attempts":3,"window_minutes":10,"ban_minutes":0,"automatic_bans":null}}""").jsonObject)!!
        assertEquals("Disabled", permanent.fields.first { it.label == "Automatic bans" }.value)
        assertEquals("Permanent", permanent.fields.first { it.label == "Automatic ban duration" }.value)
        assertEquals("Unavailable", permanent.fields.first { it.label == "Active automatic bans" }.value)
        assertTrue(permanent.fields.none { it.label == "Active ban" })
        // An older server without the object keeps only the reported RDP policy card.
        assertNull(failedLoginCard(buildJsonObject { put("port", 3389) }))
    }
}

/** The More directory labels administration-only rows when the session is monitoring-only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class MoreScopeLabelTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun directory(administration: Boolean, onFeature: (Feature) -> Unit = {}) {
        ui.setContent { RdpTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            MoreScreen(onFeature, onConnections = {}, administration = administration)
        } } }
        ui.onNodeWithText("Advanced tools").performScrollTo().performClick()
    }

    @Test fun monitoringModeLabelsAdministrationOnlyRows() {
        directory(administration = false)
        ui.onNodeWithTag("feature-Protection").assertExists()
        // Every administration-only feature row carries the Admin label in a monitoring session.
        ui.onAllNodes(hasText("Admin")).assertCountEquals(Feature.entries.count { it.requiresAdministration })
        // Primary monitoring rows carry no admin label.
        ui.onNodeWithTag("feature-Processes").assertExists()
        ui.onNodeWithText("Processes").assertExists()
    }

    @Test fun administrationModeShowsNoAdminLabels() {
        directory(administration = true)
        ui.onAllNodes(hasText("Admin", substring = true)).assertCountEquals(0)
    }
}

/** The demo shell proves the repeated header rows are gone end to end. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ShellHeaderJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()
    @org.junit.Before fun enterTools() = ui.enterPrivateTools()
    private val model get() = ViewModelProvider(ui.activity)[RdpViewModel::class.java]
    private fun dock(label: String) {
        if (label in setOf("Protection", "Backups")) {
            dock("Manage")
            ui.onNodeWithTag("app-content").performScrollToNode(hasTestTag("feature-$label"))
            ui.onNodeWithTag("feature-$label").performClick()
            return
        }
        val tab = if (label == "More") "Manage" else label
        ui.onNodeWithTag("section-navigation").assertIsDisplayed()
        ui.onNode(hasText(tab) and hasClickAction() and hasAnyAncestor(hasTestTag("section-navigation"))).performClick()
    }

    @Test fun shellKeepsOneCompactHeaderAndNoRepeatedPageChrome() {
        ui.runOnIdle { model.preview() }
        ui.waitForIdle()
        val bar = ui.onNodeWithTag("shell-top-bar").fetchSemanticsNode().boundsInRoot
        check(bar.height <= 64f) { "The shared header is no longer one compact row: ${bar.height}px tall." }
        ui.onNodeWithText("Last reading", substring = true).assertDoesNotExist()
        dock("Backups")
        ui.onNodeWithTag("page-title-Backups").assertIsDisplayed()
        val title = ui.onNodeWithTag("page-title-Backups").fetchSemanticsNode().boundsInRoot
        check(title.top - bar.bottom <= 140f) { "Repeated page introductions returned above the title: ${title.top - bar.bottom}px." }
        ui.onNodeWithText("Back to tools").assertDoesNotExist()
        ui.onNodeWithText("Refresh section", substring = true).assertDoesNotExist()
        ui.onAllNodes(hasText("Refresh", substring = true)).assertCountEquals(0)
        ui.onAllNodesWithContentDescription("Go back").assertCountEquals(1)
        dock("Activity")
        ui.onNodeWithTag("page-title-Activity").assertIsDisplayed()
        ui.onNodeWithText("Refresh activity").assertDoesNotExist()
        ui.onNodeWithTag("section-navigation").assertIsDisplayed()
    }
}
