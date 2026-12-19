package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
class GoogleHealthJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun start(
        initialVm: String? = null,
        load: suspend () -> GoogleHealth = { decodeGoogleHealth(healthFixture()) },
        ack: suspend (Long) -> Unit = { error("Unexpected acknowledgement") }
    ) {
        ui.setContent {
            RdpTheme {
                var screen by remember { mutableStateOf("Health") }
                if (screen == "Health") GoogleHealthScreen(initialVm, load, ack,
                    expired = { screen = "Expired" }, back = { screen = "Returned" },
                    logout = { screen = "Signed out" },
                    push = { if (it) Text("Push available") })
                else Text(screen)
            }
        }
    }

    private fun find(label: String, substring: Boolean = false): SemanticsNodeInteraction {
        ui.onNodeWithTag("google-health").performScrollToNode(hasText(label, substring = substring))
        return ui.onNodeWithText(label, substring = substring)
    }

    @Test fun followsOneVmThroughAcknowledgementTimelineAndBackupEvidence() {
        var stamp: Long? = null
        val writes = mutableListOf<Long>()
        val response = CompletableDeferred<Unit>()
        start(load = { decodeGoogleHealth(healthFixture(stamp)) }, ack = {
            writes.add(it)
            response.await()
            stamp = 1699999999L
        })
        find("Push available").assertIsDisplayed()
        find("View incidents · 1 open").performClick()
        find("Disk full").assertIsDisplayed()
        find("Acknowledge").performClick()
        find("Acknowledging…").assertIsNotEnabled()
        ui.runOnIdle { response.complete(Unit) }
        find("Acknowledged ·", substring = true).assertIsDisplayed()
        ui.runOnIdle { assertEquals(listOf(4000000000L), writes) }
        ui.onNodeWithText("Acknowledge").assertDoesNotExist()
        find("Unacknowledged").performClick()
        find("No incidents match this filter.").assertIsDisplayed()
        find("Timeline").performClick()
        find("Disk alert").assertIsDisplayed()
        ui.onNodeWithText("First contact").assertDoesNotExist()
        find("Backups").performClick()
        find("Last successful backup").assertIsDisplayed()
        find("Failed ·", substring = true).assertIsDisplayed()
    }

    @Test fun oldHostLeavesMyVmsAvailable() {
        start(load = { throw Rejected(404) })
        ui.onNodeWithText("doesn’t support fleet health", substring = true).assertIsDisplayed()
        ui.onNodeWithText("My VMs").performClick()
        ui.onNodeWithText("Returned").assertIsDisplayed()
    }

    @Test fun unreachableHostDoesNotMarkEveryVmOffline() {
        var available = false
        start(load = { if (!available) throw IOException() else decodeGoogleHealth(healthFixture()) })
        ui.onNodeWithText("VM status is unknown", substring = true).assertIsDisplayed()
        ui.runOnIdle { available = true }
        ui.onNodeWithText("Retry now").performClick()
        find("Waiting for first reading").assertIsDisplayed()
        ui.onNodeWithText("Sign out").performClick()
        ui.onNodeWithText("Signed out").assertIsDisplayed()
    }

    @Test fun readExpiryReturnsToSignIn() {
        start(load = { throw Rejected(401) })
        ui.onNodeWithText("Expired").assertIsDisplayed()
    }

    @Test fun alreadyResolvedWriteReloadsInsteadOfRetrying() {
        val report = decodeGoogleHealth(healthFixture())
        var writes = 0
        start(initialVm = "local", load = {
            if (writes == 0) report else report.copy(incidents = report.incidents.map {
                if (it.vm == "local") it.copy(resolved = 1700000000L) else it
            })
        }, ack = { writes++; throw Rejected(404) })
        find("Inbox").performClick()
        find("Acknowledge").performClick()
        find("No incidents match this filter.").assertIsDisplayed()
        find("Resolved").performClick()
        find("Disk full").assertIsDisplayed()
        ui.onNodeWithText("Acknowledge").assertDoesNotExist()
        ui.runOnIdle { assertEquals(1, writes) }
    }

    @Test fun unlinkedSelectionDoesNotSilentlyShowAnotherVm() {
        val report = decodeGoogleHealth(healthFixture())
        start(initialVm = remoteVm, load = { report.copy(machines = report.machines - remoteVm) })
        find("no longer linked", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Office").assertDoesNotExist()
    }

    @Test fun failedWriteCanBeRetriedAndForbiddenWriteExpiresSession() {
        var attempts = 0
        start(initialVm = "local", ack = {
            if (++attempts == 1) throw IOException() else throw Rejected(403)
        })
        find("Inbox").performClick()
        find("Acknowledge").performClick()
        find("Couldn’t confirm this change", substring = true).assertIsDisplayed()
        find("Acknowledge").performClick()
        ui.onNodeWithText("Expired").assertIsDisplayed()
        ui.runOnIdle { assertEquals(2, attempts) }
    }
}
