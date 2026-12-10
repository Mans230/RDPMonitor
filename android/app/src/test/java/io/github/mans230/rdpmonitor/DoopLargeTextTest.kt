package io.github.mans230.rdpmonitor

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.data.DemoData
import io.github.mans230.rdpmonitor.feature.overview.OverviewScreen
import io.github.mans230.rdpmonitor.ui.RdpApp
import io.github.mans230.rdpmonitor.ui.components.AppearanceShell
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import io.github.mans230.rdpmonitor.ui.theme.Ground
import androidx.compose.material3.Surface
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w320dp-h740dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class DoopLargeTextTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun everyRootTabAndTheLastManagementGroupRemainReachableAtLargeText() {
        val model = RdpViewModel(ui.activity.application)
        ui.runOnUiThread { model.preview() }
        ui.setContent { RdpTheme { CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
            AppearanceShell { RdpApp(model, {}) }
        } } }
        listOf("Overview", "Bandwidth", "Activity", "Manage").forEach { label ->
            val tab = ui.onNode(hasText(label) and hasClickAction() and hasAnyAncestor(hasTestTag("section-navigation")))
            tab.performClick().assertIsSelected()
            ui.onNodeWithTag("app-content").performScrollToIndex(0)
            val bounds = tab.fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.height >= 44f && bounds.width >= 60f)
            capture("320-doop-${label.lowercase()}-large-text")
        }
        ui.onNodeWithTag("app-content").performScrollToNode(hasTestTag("feature-Settings"))
        ui.onNodeWithTag("feature-Settings").assertIsDisplayed().performClick()
        ui.onNodeWithTag("page-title-Settings & alerts").assertExists()
    }

    @Test fun aFullMemoryReadingAndItsUnitFitTheHeroAtLargeText() {
        val snapshot = DemoData.snapshot().copy(ram = 100.0)
        ui.setContent { RdpTheme { CompositionLocalProvider(LocalDensity provides Density(1f, 1.5f)) {
            Surface(color = Ground) {
                Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp)) {
                    OverviewScreen(snapshot, AppState(demo = true, snapshot = snapshot))
                }
            }
        } } }
        ui.onNodeWithTag("memory-number").performScrollTo().assertIsDisplayed()
        val hero = ui.onNodeWithTag("memory-hero").fetchSemanticsNode().boundsInRoot
        val unit = ui.onNodeWithTag("memory-unit").fetchSemanticsNode().boundsInRoot
        assertTrue("The percent unit was clipped by the card", unit.right <= hero.right - 12f)
        capture("320-doop-memory-100-large-text")
    }

    private fun capture(name: String) {
        ui.runOnIdle {
            val view = ui.activity.window.decorView
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
            File("build/reports/app-journeys/$name.png").apply { parentFile!!.mkdirs() }
                .outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        }
    }
}
