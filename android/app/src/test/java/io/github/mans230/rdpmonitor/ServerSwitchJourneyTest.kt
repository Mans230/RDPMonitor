package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import org.junit.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import kotlinx.serialization.json.*

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
class ServerSwitchJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val rows = MachineDirectory("test@example.invalid", listOf(
        Machine("local", "Office", true, 4.0, 42.0), Machine(remoteVm, "Build", false, null, null)))

    @Test fun resumeOnlyAnAccountServerEvenWhenOffline() {
        Assert.assertEquals(remoteVm, rows.resumeServer(remoteVm))
        Assert.assertNull(rows.resumeServer("removed"))
        Assert.assertEquals("local", rows.copy(machines = rows.machines.take(1)).resumeServer(null))
    }

    @Test fun toolsMustBelongToSelectedServerAndHaveData() {
        val result = Json.parseToJsonElement("""{"vm":"local","history":{},"watchdog":null}""").jsonObject
        Assert.assertEquals(setOf("history"), result.serverTools("local"))
        Assert.assertTrue(runCatching { result.serverTools(remoteVm) }.isFailure)
    }

    @Test fun switchInActivityAndManageWithoutReturningHome() {
        val health = decodeGoogleHealth(healthFixture())
        var target = ""
        ui.setContent { RdpTheme {
            var id by remember { mutableStateOf("local") }
            var page by remember { mutableIntStateOf(4) }
            var show by remember { mutableStateOf(false) }
            key(id) {
                VmDashboard(null, null, {}, { show = true }, page = page, select = { page = it },
                    name = rows.machines.single { it.id == id }.name, activity = health.onlyMachine(id),
                    openTool = { target = "$id:$it" })
                if (show) ServerSwitcher(rows, id, null, { id = it; show = false }, { target = "add" }, { show = false })
            }
        } }
        ui.onNodeWithText("Disk alert").assertExists()
        ui.onNodeWithTag("switch-server").performClick()
        ui.onNodeWithText("Build").performClick()
        ui.onNodeWithText("First contact").assertExists()
        ui.onNodeWithText("Disk alert").assertDoesNotExist()
        ui.onNodeWithText("Manage").performClick()
        ui.onNodeWithTag("switch-server").performClick()
        ui.onNodeWithText("Office").performClick()
        ui.onNodeWithText("Private server connections").assertDoesNotExist()
        ui.onNodeWithText("Workspace").assertDoesNotExist()
        ui.onNodeWithText("Application watchdog").performScrollTo().performClick()
        ui.runOnIdle { Assert.assertEquals("local:watchdog", target) }
        ui.onNodeWithTag("switch-server").performClick()
        ui.onNodeWithText("Add server").performClick()
        ui.runOnIdle { Assert.assertEquals("add", target) }
    }
}
