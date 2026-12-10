package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.feature.connect.ConnectScreen
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
class DoopScopeChoiceTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun scopeChoiceIsARequestAndNeverGrantsAdministration() {
        val model = RdpViewModel(ui.activity.application)
        ui.setContent { RdpTheme { val state by model.state.collectAsState(); ConnectScreen(state, model, {}) } }
        ui.onNodeWithText("Monitoring").assertIsSelected()
        ui.onNodeWithText("Administration").performClick().assertIsSelected()
        ui.runOnIdle {
            assertEquals("administration", model.state.value.requestedScope)
            assertFalse(model.state.value.administration)
            assertFalse(model.state.value.connected)
        }
        ui.onNodeWithText("Monitoring").performClick().assertIsSelected()
        ui.runOnIdle { assertEquals("monitoring:read", model.state.value.requestedScope) }
    }

    @Test fun pendingApprovalCannotChangeTheRequestedGrantUnderneathTheCode() {
        val model = RdpViewModel(ui.activity.application)
        val pending = mutableStateOf(false)
        ui.setContent { RdpTheme {
            val state by model.state.collectAsState()
            ConnectScreen(state.copy(shortPairingCode = if (pending.value) "TEST-1234" else null), model, {})
        } }
        ui.runOnIdle { pending.value = true }
        ui.onNodeWithText("Administration").assertIsNotEnabled()
        ui.onNodeWithText("Monitoring").assertIsSelected().assertIsNotEnabled()
        ui.runOnIdle {
            assertEquals("monitoring:read", model.state.value.requestedScope)
            assertFalse(model.state.value.administration)
        }
    }
}
