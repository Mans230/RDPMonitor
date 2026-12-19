package io.github.mans230.rdpmonitor

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.core.model.Traffic
import io.github.mans230.rdpmonitor.feature.bandwidth.BandwidthScreen
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class BandwidthRecoveryTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    @Test fun fileAccessDoesNotDependOnWhetherAccountingIsAvailable() {
        val traffic = mutableStateOf<Traffic?>(null)
        var opens = 0
        ui.setContent { RdpTheme { Column(Modifier.verticalScroll(rememberScrollState())) {
            BandwidthScreen(traffic.value, onFiles = { opens++ })
        } } }
        ui.onNodeWithText("Server files").performScrollTo().performClick()
        ui.runOnIdle { traffic.value = Traffic(emptyList(), null) }
        ui.onNodeWithText("Server files").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(2, opens) }
        ui.onNodeWithText("Usage is unknown.", substring = true).assertExists()
    }
}
