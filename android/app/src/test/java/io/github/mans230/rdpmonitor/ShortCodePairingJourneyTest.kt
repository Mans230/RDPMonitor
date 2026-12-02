package io.github.mans230.rdpmonitor

import android.content.Context
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.feature.connect.ConnectScreen
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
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
class ShortCodePairingJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun pollingStopsOnBackgroundAndScreenExitAndCancelClearsTheCode() {
        val polls = AtomicInteger()
        val stopped = AtomicInteger()
        val api = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (status, body) = when (request.url.encodedPath) {
                "/health" -> 200 to """{"ok":true,"auth":"passkey","mobile_pairing":true}"""
                "/api/mobile/v1/code/start" -> 201 to
                    """{"request":"${"r".repeat(43)}","confirmation_code":"ABCD-1234","expires_in":300}"""
                "/api/mobile/v1/code/status" -> {
                    polls.incrementAndGet()
                    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
                    while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(5)
                    if (chain.call().isCanceled()) stopped.incrementAndGet()
                    throw IOException("Fixture ended")
                }
                else -> error("Unexpected route")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture")
                .code(status).body(body.toResponseBody()).build()
        }.build())
        lateinit var model: RdpViewModel
        val show = mutableStateOf(true)
        val owner = object : LifecycleOwner {
            override val lifecycle = LifecycleRegistry(this)
        }
        ui.runOnUiThread {
            ui.activity.getSharedPreferences("app_identity", Context.MODE_PRIVATE).edit()
                .putString("subject", "short-code-fixture").putString("connector_owner", "short-code-fixture").commit()
            owner.lifecycle.currentState = Lifecycle.State.STARTED
            model = RdpViewModel(ui.activity.application, api)
        }
        ui.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                val state = model.state.collectAsStateWithLifecycle()
                if (show.value) RdpTheme { ConnectScreen(state.value, model, {}) }
            }
        }

        ui.runOnIdle { model.connect("Fixture", "https://pc.fixture.ts.net") }
        ui.waitUntil(5_000) { ui.onAllNodesWithText("ABCD-1234").fetchSemanticsNodes().isNotEmpty() }
        ui.onNodeWithText("ABCD-1234").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Open Pair Phone on Windows and enter this code.").assertIsDisplayed()
        assertEquals(0, polls.get())

        ui.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        waitForNetwork { polls.get() == 1 }
        ui.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.STARTED }
        waitForNetwork { stopped.get() == 1 }
        assertEquals("ABCD-1234", model.state.value.shortPairingCode)

        ui.runOnUiThread { owner.lifecycle.currentState = Lifecycle.State.RESUMED }
        waitForNetwork { polls.get() == 2 }
        ui.runOnIdle { show.value = false }
        ui.onNodeWithText("ABCD-1234").assertDoesNotExist()
        waitForNetwork { stopped.get() == 2 }
        ui.runOnIdle { show.value = true }
        ui.onNodeWithText("ABCD-1234").assertExists()
        waitForNetwork { polls.get() == 3 }
        ui.onNodeWithText("Cancel pairing").performClick()
        ui.onNodeWithText("ABCD-1234").assertDoesNotExist()
        waitForNetwork { stopped.get() == 3 }
        assertNull(model.state.value.shortPairingCode)
        assertEquals(3, polls.get())
    }

    private fun waitForNetwork(condition: () -> Boolean) = ui.waitUntil(5_000) { ui.runOnIdle(condition) }
}
