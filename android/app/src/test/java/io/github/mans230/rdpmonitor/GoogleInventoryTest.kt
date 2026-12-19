package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w360dp-h720dp-mdpi")
class GoogleInventoryTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    private fun show(body: String?, current: Boolean = true) {
        val data = body?.let { Json.parseToJsonElement(it).jsonObject }
        ui.setContent {
            RdpTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) { GoogleInventory(data, current) }
            }
        }
    }

    private fun visible(fragment: String) {
        ui.onNodeWithText(fragment, substring = true).performScrollTo().assertIsDisplayed()
    }

    @Test fun limitedEvidenceAndThresholdsAreVisibleInTheParentScroll() {
        show("""
            {"at":1800000000,"pending":3,"reboot":true,"disk":"warning","disk_c":60,"zone_c":89,
             "certs":[1800000000,1802592000,null,1802592001],
             "software":{"Git":"2.45.0","Local app 1":null},"other":19}
        """)
        visible("All statuses refer to the last observation.")
        visible("Pending software updates · 3")
        visible("Update restart · required")
        visible("Disk health · warning")
        visible("60 °C · high")
        visible("thermal zone · 89 °C")
        visible("Certificate 1 · expired on")
        visible("Certificate 2 · expires within 30 days")
        visible("Certificate 3 · expiry unknown")
        visible("Certificate 4 · expires on")
        visible("Git · 2.45.0")
        visible("Local app 1 · version unknown")
        visible("omitted for privacy · 19")
    }

    @Test fun malformedMeasurementsCannotImplyHealthyOrDisplayPrivateText() {
        show("""
            {"at":1800000000,"pending":"0","reboot":"false","disk":{"name":"private"},
             "disk_c":0,"zone_c":999,"certs":[{},true],"software":{"C:/private":"1"},"other":0}
        """)
        visible("Pending software updates · unknown")
        visible("Update restart · unknown")
        visible("Disk health · unknown or unsupported")
        visible("Hottest reporting disk · unknown or unsupported")
        visible("Hottest reporting thermal zone · unknown or unsupported")
        visible("Certificate 1 · expiry unknown")
        visible("Software inventory unavailable")
        ui.onNodeWithText("private", substring = true).assertDoesNotExist()
    }

    @Test fun togglesLongInventoryAndDistinguishesUnselectedCertificates() {
        show("""
            {"at":1800000000,"pending":0,"reboot":false,"disk":"healthy","certs":[],
             "software":{"Git":"1","Python":"2","PowerShell":"3","Tailscale":"4","7-Zip":"5",
                         "WinRAR":"6","Zoom Workplace":"7"},"other":0}
        """)
        visible("Pending software updates · 0")
        visible("Update restart · not indicated")
        visible("No certificates selected")
        ui.onNodeWithText("Zoom Workplace · 7").assertDoesNotExist()
        ui.onNodeWithText("Show all 7 products").performScrollTo().performClick()
        visible("Zoom Workplace · 7")
        ui.onNodeWithText("Show fewer products").performScrollTo().performClick()
        ui.onNodeWithText("Zoom Workplace · 7").assertDoesNotExist()
    }

    @Test fun staleInventoryCannotShowAHealthyDisk() {
        show("""{"at":1800000000,"disk":"healthy"}""", current = false)
        visible("Inventory readings are stale")
        ui.onNodeWithText("Disk health · healthy").assertDoesNotExist()
    }

    @Test fun missingSectionDoesNotSuggestAnEmptyInventory() {
        show(null)
        visible("Inventory unavailable")
        ui.onNodeWithText("No tracked products detected").assertDoesNotExist()
    }
}
