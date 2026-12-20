package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.core.model.ProcessRow
import io.github.mans230.rdpmonitor.data.*
import io.github.mans230.rdpmonitor.feature.activity.*
import io.github.mans230.rdpmonitor.feature.more.*
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class CossInteractionTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    @Test fun appReviewUsesOnlyCompleteCurrentGroups() {
        val sample = DemoData.snapshot()
        val group = sample.apps!!.first().copy(name = "worker.exe", processCount = 2, pids = listOf(70, 71))
        val live = sample.copy(apps = listOf(group), processes = emptyList())
        assertTrue(appEndTargets(live.copy(stale = true), group.name).isEmpty())
        for (ids in listOf(listOf(70), listOf(4, 70), listOf(70, 70))) {
            assertTrue(appEndTargets(live.copy(apps = listOf(group.copy(pids = ids))), group.name).isEmpty())
        }
        var reviewed = emptyList<ProcessRow>()
        ui.setContent { RdpTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            RunningApps(live, onEnd = { reviewed = it })
        } } }
        ui.onNodeWithText("Memory").performClick().assertIsSelected()
        ui.onNodeWithText("CPU").performClick().assertIsSelected()
        ui.onNodeWithTag("running-app-worker.exe").performScrollTo().performClick()
        ui.onNodeWithText("End task").performClick()
        ui.runOnIdle { assertEquals(group.pids, reviewed.map { it.pid }) }
    }
    @Test fun longProcessListScrollsInsideABoundedViewportAndKeepsReviewNearby() {
        val rows = (10..110).map { ProcessRow(it, "worker-$it.exe", 1.0, 1048576) }
        var reviewed = emptyList<ProcessRow>()
        ui.setContent { RdpTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            ProcessWorkspace(DemoData.snapshot().copy(processes = rows), {}, { reviewed = it })
        } } }
        ui.onNodeWithTag("process-list").performScrollTo()
        val bounds = ui.onNodeWithTag("process-list").fetchSemanticsNode().boundsInRoot
        assertTrue(bounds.height <= 361f)
        ui.onNodeWithTag("process-list").performScrollToNode(hasTestTag("process-110"))
        ui.onNodeWithTag("process-110").assertIsDisplayed()
        ui.onNodeWithTag("select-process-110").performClick()
        ui.onNodeWithText("Review end action").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf(110), reviewed.map { it.pid }) }
    }
    @Test fun processSelectionAndDetailsKeepExactPidAndFiltersClearHiddenSelections() {
        val rows = listOf(ProcessRow(17, "worker.exe", 12.0, 1048576), ProcessRow(18, "worker.exe", 0.0, 2097152), ProcessRow(4, "System", 1.0, 0))
        var reviewed = emptyList<ProcessRow>()
        ui.setContent { RdpTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            ProcessWorkspace(DemoData.snapshot().copy(processes = rows), {}, { reviewed = it })
        } } }
        ui.onNodeWithTag("select-process-4").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithTag("select-process-18").performScrollTo().performClick()
        ui.onNodeWithText("Review end action").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(listOf(18), reviewed.map { it.pid }) }
        ui.onNodeWithText("CPU ≥ 5%").performScrollTo().performClick()
        ui.onNodeWithTag("process-18").assertDoesNotExist()
        ui.onNodeWithText("Review end action").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithTag("process-17").performScrollTo().performClick()
        ui.onNodeWithText("Process ID").assertIsDisplayed()
        ui.onNodeWithText("17").assertIsDisplayed()
        ui.onNodeWithText("Done").performClick()
    }
    @Test fun backupControlsReviewOnlyTheSupportedScheduleAndSavedSourceChanges() {
        var payload: JsonObject? = null
        ui.setContent { RdpTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            BackupWorkspace(DemoDocuments.at("/api/backup"), DemoDocuments.at("/api/setup"), true, { _, body -> payload = body }, {})
        } } }
        ui.onNodeWithText("Review changes").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals("setup", payload!!["action"]!!.jsonPrimitive.content)
            assertEquals("schedule", payload!!["op"]!!.jsonPrimitive.content)
            assertEquals("03:00", payload!!["value"]!!.jsonPrimitive.content)
            assertEquals(3, payload!!["keep_local_copies"]!!.jsonPrimitive.int)
        }
        ui.onNodeWithTag("retention-control").performScrollTo().performClick()
        ui.onNodeWithText("7 copies maximum").performClick()
        ui.onNodeWithText("Review changes").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(7, payload!!["keep_local_copies"]!!.jsonPrimitive.int) }
        ui.onNodeWithText("7 copies maximum").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Back up selected folders").performScrollTo().assertIsEnabled()
        ui.onNodeWithTag("backup-source-0").performScrollTo().performClick()
        ui.onNodeWithText("Back up selected folders").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("Review source changes").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("sources", payload!!["op"]!!.jsonPrimitive.content); assertEquals(1, payload!!["paths"]!!.jsonArray.size) }
    }
    @Test fun scheduleValidationMatchesServerModesAndBounds() {
        assertTrue(validBackupSchedule("daily", "03:00")); assertFalse(validBackupSchedule("daily", "25:00"))
        assertTrue(validBackupSchedule("interval", "168")); assertFalse(validBackupSchedule("interval", "169"))
        assertFalse(validBackupSchedule("daily", "03:00,04:00")); assertTrue(validBackupSchedule("times", "03:00,04:00"))
        assertFalse(validBackupSchedule("interval", "1.5")); assertFalse(validBackupSchedule("unknown", "03:00"))
        assertFalse(validBackupSchedule("times", List(25) { "03:00" }.joinToString(",")))
    }

    @Test fun olderServerCannotSilentlyAcceptAnUnsupportedRetentionEdit() {
        val original = DemoDocuments.at("/api/setup").jsonObject
        val backup = original.getValue("backup").jsonObject
        val old = JsonObject(original + ("backup" to JsonObject(backup - "retention_editable")))
        var sent: JsonObject? = null
        ui.setContent { RdpTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            BackupWorkspace(DemoDocuments.at("/api/backup"), old, true, { _, body -> sent = body }, {})
        } } }
        ui.onNodeWithTag("retention-control").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithText("Review changes").performScrollTo().performClick()
        ui.runOnIdle { assertNotNull(sent); assertNull(sent!!["keep_local_copies"]) }
    }

    @Test fun cancellingTheTimePickerDoesNotChangeThePolicyOrSendAnAction() {
        var sent: JsonObject? = null
        ui.setContent { RdpTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            BackupWorkspace(DemoDocuments.at("/api/backup"), DemoDocuments.at("/api/setup"), true, { _, body -> sent = body }, {})
        } } }
        ui.onNodeWithText("3:00 AM").performScrollTo().performClick()
        ui.onNode(hasText("Cancel") and hasClickAction()).performClick()
        ui.runOnIdle { assertNull(sent) }
        ui.onNodeWithText("3:00 AM").assertExists()
    }
}
