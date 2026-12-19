package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import org.junit.After
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
class GoogleWorkspaceEntryJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @After fun reset() = clearGoogleWorkspace(ui.activity)

    @Test fun pickerAndDashboardBothReachSearchAndOpenOnlyTheSelectedVm() {
        val health = decodeGoogleHealth(healthFixture())
        val directory = MachineDirectory("", listOf(Machine("local", "Office", true, 0.0, 42.5)))
        ui.setContent {
            RdpTheme {
                var route by remember { mutableStateOf("picker") }
                when (route) {
                    "picker" -> MachinePicker(directory, null, onOpen = { route = "dashboard" },
                        retry = {}, logout = {}, add = {}, workspace = { route = "workspace" })
                    "dashboard" -> VmDashboard(null, null, retry = {}, logout = {}, page = 0,
                        select = {}, workspace = { route = "workspace" })
                    "workspace" -> GoogleWorkspace(health, "synthetic-session", 120,
                        go = { action, vm -> route = "$action/$vm" },
                        back = { route = "picker" }, refresh = {}, options = {})
                    else -> Text(route)
                }
            }
        }
        ui.onNodeWithText("Workspace").performClick()
        ui.onNodeWithContentDescription("My VMs").performClick()
        ui.onNodeWithText("Office").performClick()
        ui.onNodeWithContentDescription("Workspace").performClick()
        ui.onNodeWithTag("workspace-search").performTextInput("Build watchdog")
        ui.onNodeWithText("Watchdog").performClick()
        ui.onNodeWithText("watchdog/$remoteVm").assertIsDisplayed()
    }
}
