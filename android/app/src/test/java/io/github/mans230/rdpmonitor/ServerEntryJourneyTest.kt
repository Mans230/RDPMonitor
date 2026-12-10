package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.feature.connect.*
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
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
class ServerEntryJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    @Test @Config(qualifiers = "w320dp-h640dp-mdpi")
    fun connectionFailureReturnsTheFormToItsHeading() {
        val model = ViewModelProvider(ui.activity, ViewModelProvider.AndroidViewModelFactory(ui.activity.application))[RdpViewModel::class.java]
        val state = mutableStateOf(AppState())
        ui.setContent { RdpTheme { ConnectScreen(state.value, model, {}) } }
        val form = ui.onNode(hasScrollAction() and hasAnyDescendant(hasTestTag("add-server-heading")))
        form.performTouchInput { swipeUp() }
        ui.runOnIdle { state.value = state.value.copy(message = "Private HTTPS failed. Check the server connection.") }
        ui.waitForIdle()
        ui.onNodeWithTag("add-server-heading").assertIsDisplayed()
        val range = form.fetchSemanticsNode().config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals(0f, range.value(), 0f)
        ui.onNodeWithText("Check private connection").assertIsDisplayed()
    }
    @Test fun validatesBeforeCallingTheRealConnectionBoundary() {
        val model = ViewModelProvider(ui.activity, ViewModelProvider.AndroidViewModelFactory(ui.activity.application))[RdpViewModel::class.java]
        var submitted: Pair<String, String>? = null
        ui.setContent { RdpTheme { ConnectScreen(AppState(), model, {}, connect = { name, url -> submitted = name to url }) } }
        ui.onNodeWithText("Check private connection").performClick()
        ui.onNodeWithText("Use your server's private HTTPS address.").assertExists()
        ui.onNodeWithContentDescription("Server name").performTextInput(" Work ")
        ui.onNodeWithContentDescription("Server address").performTextInput("http://work.tailnet.ts.net")
        ui.onNodeWithText("Check private connection").performClick()
        ui.runOnIdle { assertNull(submitted) }
        ui.onNodeWithContentDescription("Server address").performTextReplacement("https://work.tailnet.ts.net")
        ui.onNodeWithText("Check private connection").performClick()
        ui.runOnIdle { assertEquals("Work" to "https://work.tailnet.ts.net", submitted); assertFalse(model.state.value.connected) }
    }
    @Test fun serverAddressAloneCanStartPairing() {
        val model = ViewModelProvider(ui.activity, ViewModelProvider.AndroidViewModelFactory(ui.activity.application))[RdpViewModel::class.java]
        var submitted: Pair<String, String>? = null
        ui.setContent { RdpTheme { ConnectScreen(AppState(), model, {}, connect = { name, url -> submitted = name to url }) } }
        ui.onNodeWithContentDescription("Server address").performTextInput("https://work.example.test:9443")
        ui.onNodeWithText("Check private connection").performClick()
        ui.runOnIdle { assertEquals("work" to "https://work.example.test:9443", submitted) }
    }
    @Test fun approvalCodeAndScopeRemainVisibleBeforeBrowserLaunch() {
        val model = ViewModelProvider(ui.activity, ViewModelProvider.AndroidViewModelFactory(ui.activity.application))[RdpViewModel::class.java]
        val url = "https://work.tailnet.ts.net/mobile/approve"
        var opened: String? = null
        val state = AppState(selected = ServerProfile(name = "Work", origin = "https://work.tailnet.ts.net"),
            pairingCode = "ABCD-1234", pairingUrl = url, pairingExpiresAt = System.currentTimeMillis() + 600000, requestedScope = "administration")
        ui.setContent { RdpTheme { ConnectScreen(state, model, { opened = it }) } }
        ui.onNodeWithText("ABCD-1234").performScrollTo().assertIsDisplayed()
        ui.onAllNodesWithText("Administration").assertCountEquals(2)
        ui.runOnIdle { assertNull(opened); assertFalse(model.state.value.connected) }
        ui.onNodeWithText("Continue in browser").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(url, opened); assertFalse(model.state.value.connected) }
    }
    @Test fun secretBearingOrPublicAddressesNeverPassTheFormBoundary() {
        listOf("http://work.tailnet.ts.net", "https://user:secret@work.tailnet.ts.net", "https://work.tailnet.ts.net/?token=secret", "https://199.47.241.111").forEach {
            val error = serverFormError("Work", it)
            assertNotNull(error); assertFalse(error!!.contains("secret"))
        }
        assertNull(serverFormError(" ", "https://work.tailnet.ts.net"))
        assertNull(serverFormError("Work", "https://work.tailnet.ts.net"))
    }
}
