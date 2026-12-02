package io.github.mans230.rdpmonitor.feature.fleet

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.storage.CachedDisk
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import java.io.File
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
class FleetScreenTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val alpha = ServerProfile("one", "Build", "https://build.example.test")
    private val beta = ServerProfile("two", "Storage", "https://storage.example.test")
    private val now = 1_790_000_000_000L

    private fun show(cards: List<FleetCardData>?, signedIn: Boolean = true, onRefresh: () -> Unit = {}, onSelect: (ServerProfile) -> Unit = {}) {
        ui.setContent { RdpTheme { Surface {
            BoxWithConstraints(Modifier.fillMaxSize()) {
                val columns = fleetColumns(maxWidth - 48.dp, LocalDensity.current.fontScale)
                LazyColumn(contentPadding = PaddingValues(horizontal = 24.dp)) {
                    fleetContent(cards, signedIn, false, columns, now, alpha, connected = false,
                        unreachable = true, enabled = true, onRefresh = onRefresh, onConnections = {}, onSelect = onSelect)
                }
            }
        } } }
    }

    private fun verifyCards(columns: Int, screenshot: String) {
        var selected: ServerProfile? = null
        var refreshed = false
        show(listOf(
            FleetCardData(alpha, now + 60_000,
                FleetReading(0.0, null, listOf(CachedDisk("C:", 53.5), CachedDisk("D:")), now - 60_000),
                FleetAlerts("CPU warning", "Disk recovered", now + 60_000)),
            FleetCardData(beta),
        ), onRefresh = { refreshed = true }, onSelect = { selected = it })

        val first = ui.onNodeWithTag("fleet-server-one")
        val second = ui.onNodeWithTag("fleet-server-two")
        val a = first.fetchSemanticsNode().boundsInRoot
        val b = second.fetchSemanticsNode().boundsInRoot
        if (columns == 1) assertTrue(b.top > a.top) else {
            assertEquals(a.top, b.top, 0.5f)
            assertTrue(b.left > a.left)
        }
        first.assertTextContains("0.0%").assertTextContains("53.5%").assertTextContains(alpha.origin)
        assertFalse(first.fetchSemanticsNode().config[androidx.compose.ui.semantics.SemanticsProperties.Text].any {
            it.text == "RAM" || it.text == "Disk D:"
        })
        ui.onNodeWithText("Stale cached reading", substring = true).assertExists()
        ui.onNodeWithText("Server unreachable").assertExists()
        ui.onNodeWithText("Phone alerts muted", substring = true).assertExists()
        second.assertTextContains("Signed out · reconnect to sign in")
        capture(screenshot)
        second.performClick()
        ui.onNodeWithText("Refresh cached readings").performClick()
        ui.runOnIdle { assertEquals(beta, selected); assertTrue(refreshed) }
    }

    @Test fun phoneStacksCardsAndForwardsExactProfile() = verifyCards(1, "390-fleet")

    @Test @Config(qualifiers = "w768dp-h1024dp-mdpi")
    fun tabletPlacesCardsSideBySide() = verifyCards(2, "768-fleet")

    @Test fun signedOutWorkspaceHidesEvenPreviouslyLoadedCards() {
        show(listOf(FleetCardData(alpha)), signedIn = false)
        ui.onNodeWithText("Signed out. Choose a workspace to see its saved servers.").assertIsDisplayed()
        ui.onNodeWithTag("fleet-server-one").assertDoesNotExist()
        ui.onNodeWithText("Refresh cached readings").assertDoesNotExist()
    }

    private fun capture(name: String) {
        lateinit var bitmap: Bitmap
        ui.runOnIdle {
            val view = ui.activity.window.decorView
            bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            view.draw(Canvas(bitmap))
        }
        val output = File("build/reports/app-journeys/$name.png").apply { parentFile!!.mkdirs() }
        output.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }
}
