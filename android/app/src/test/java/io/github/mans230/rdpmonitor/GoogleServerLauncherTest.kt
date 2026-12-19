package io.github.mans230.rdpmonitor

import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class GoogleServerLauncherTest {
    @get:Rule val ui = createAndroidComposeRule<MainActivity>()

    @Test fun googleBuildStartsAtAccountSignIn() {
        if (!BuildConfig.GOOGLE_MONITOR || BuildConfig.DIRECT_PHONE) return
        ui.waitUntil(15000) { ui.onAllNodesWithText("Continue with Google").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("Continue with Google").assertIsDisplayed()
        ui.onNodeWithText("Continue without Google").assertDoesNotExist()
        ui.onNodeWithText("Private server connections").assertDoesNotExist()
        ui.onNodeWithText("Linked VMs").assertDoesNotExist()
        ui.onNodeWithContentDescription("Go back").assertDoesNotExist()
    }
}
