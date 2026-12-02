package io.github.mans230.rdpmonitor.alerting

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowDialog
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class PhoneRulesPanelTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val profile = ServerProfile("fixture", "Test server", "https://test.invalid")

    @Test fun reviewDoesNotWriteAndFailureLeavesTheSavedRulesOnScreen() {
        val requests = mutableListOf<PhoneRules>()
        ui.setContent { RdpTheme {
            PhoneRulesPanel(profile, PhoneRules(), editable = true) { _, updated ->
                requests += updated; "Administration approval expired. Rules were not saved."
            }
        } }
        ui.onNodeWithText("Edit phone rules").performClick()
        ui.onNodeWithText("CPU alerts").performClick()
        ui.onNodeWithText("Use quiet hours").performClick()
        ui.onNodeWithText("Review changes").performClick()
        ui.onNodeWithText("Notify for: RAM, Disk").assertIsDisplayed()
        ui.onNodeWithText("Test server · https://test.invalid").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, requests.size) }
        screenshot("390-alert-rules-review", dialog = true)
        ui.onNodeWithText("Save phone rules").performClick()
        ui.onNodeWithText("Administration approval expired. Rules were not saved.").assertIsDisplayed()
        ui.onNodeWithText("Notify for: CPU, RAM, Disk").assertIsDisplayed()
        assertEquals(listOf(PhoneRules(cpu = false, quiet = true)), requests)
    }

    @Test @Config(qualifiers = "w800dp-h1100dp-mdpi") fun monitoringCanReviewButCannotEditPhoneRules() {
        ui.setContent { RdpTheme {
            PhoneRulesPanel(profile, PhoneRules(ram = false), editable = false) { _, _ -> error("Unexpected write") }
        } }
        ui.onNodeWithText("Notify for: CPU, Disk").assertIsDisplayed()
        ui.onNodeWithText("Edit phone rules").assertDoesNotExist()
        ui.onNodeWithText("Read-only · Connect with administration approval to edit rules.").assertIsDisplayed()
        screenshot("800-alert-rules-monitoring", dialog = false)
    }

    private fun screenshot(name: String, dialog: Boolean) = ui.runOnIdle {
        val view = if (dialog) ShadowDialog.getLatestDialog().window!!.decorView else ui.activity.window.decorView
        val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.draw(Canvas(image))
        val file = File("build/reports/app-journeys/$name.png")
        file.parentFile!!.mkdirs()
        file.outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
        image.recycle()
    }
}
