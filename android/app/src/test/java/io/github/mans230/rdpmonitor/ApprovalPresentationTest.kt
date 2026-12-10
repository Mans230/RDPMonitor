package io.github.mans230.rdpmonitor

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.feature.connect.ConnectScreen
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Approval presentation only; this does not stand in for a real owner passkey exchange. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ApprovalPresentationTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun anAdministrationRequestIsNotPresentedAsAddingAnotherServerOrGoogleSignIn() {
        val model = RdpViewModel(ui.activity.application)
        val state = AppState(selected = ServerProfile(id = "a", name = "Work", origin = "https://work.fixture.ts.net"),
            requestedScope = "administration", connectionScreen = true)
        ui.setContent { RdpTheme { ConnectScreen(state, model, {}) } }
        ui.onNodeWithText("Approve server tools.").assertIsDisplayed()
        ui.onNodeWithText("Google sign-in does not grant server permissions.", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Request administration").assertIsDisplayed().assertIsEnabled()
        ui.onNodeWithText("Connect your server").assertDoesNotExist()
        ui.onNodeWithText("Check private connection").assertDoesNotExist()
        ui.runOnIdle {
            val view = ui.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File("build/reports/app-journeys/390-administration-request.png").apply { parentFile!!.mkdirs() }
                .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
