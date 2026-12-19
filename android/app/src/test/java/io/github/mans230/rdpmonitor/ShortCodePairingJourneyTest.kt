package io.github.mans230.rdpmonitor

import android.content.ClipData
import android.content.ClipboardManager
import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.feature.connect.ConnectScreen
import io.github.mans230.rdpmonitor.ui.AppEntry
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

    @Test fun freshDeviceCanStartCodePairingAndPasteAnInvitationWithoutGoogle() {
        val started = AtomicInteger()
        val api = fixture { request ->
            when (request.url.encodedPath) {
                "/health" -> 200 to """{"ok":true,"auth":"passkey","mobile_pairing":true,"mobile_code_pairing":true}"""
                "/api/mobile/v1/code/start" -> {
                    assertEquals("https://panel.example.test:8443", request.header("Origin"))
                    assertNull(request.header("Authorization"))
                    assertNull(request.header("Cookie"))
                    started.incrementAndGet()
                    201 to """{"request":"${"r".repeat(43)}","confirmation_code":"C0DE-1234","expires_in":300}"""
                }
                "/api/mobile/v1/code/status" -> 200 to """{"status":"pending"}"""
                else -> error("Unexpected route ${request.url.encodedPath}")
            }
        }
        val model = ui.runOnUiThread { RdpViewModel(ui.activity.application, api) }
        ui.setContent { RdpTheme { AppEntry(model, {}, signIn = { _, _ -> error("Google must not be required") }) } }
        ui.onNodeWithText("Continue without Google").performClick()
        ui.onNodeWithText("Continue with Google").assertDoesNotExist()
        ui.onNodeWithContentDescription("Server address").performScrollTo().performTextInput("https://panel.example.test:8443")
        ui.onNodeWithText("Check private connection").performClick()
        ui.waitUntil(5_000) { ui.onAllNodesWithText("C0DE-1234").fetchSemanticsNodes().isNotEmpty() }
        assertEquals(1, started.get())
        assertFalse(model.state.value.connected)
        ui.onNodeWithText("Cancel pairing").performClick()
        val token = "a".repeat(43)
        ui.runOnIdle {
            val clipboard = ui.activity.getSystemService(ClipboardManager::class.java)
            clipboard.setPrimaryClip(ClipData.newPlainText("Fixture", "io.github.mans230.rdpmonitor://pair/confirm?host=office.example.test:9443&invite=$token"))
        }
        ui.onNodeWithText("Paste pairing link").performScrollTo().performClick()
        ui.onNodeWithText("Confirm connection").assertIsDisplayed()
        ui.onNodeWithText("office.example.test:9443").assertIsDisplayed()
        ui.onNodeWithText(token).assertDoesNotExist()
    }

    @Test fun aDisabledBridgeShowsEnablementInsteadOfAnUpdate() {
        val api = fixture { request ->
            assertEquals("/health", request.url.encodedPath)
            200 to """{"ok":true,"auth":"passkey","mobile_pairing":false,"mobile_code_pairing":false}"""
        }
        val model = ui.runOnUiThread {
            assertTrue(DeviceStore(ui.activity).useLocalOwner())
            RdpViewModel(ui.activity.application, api)
        }
        ui.setContent { RdpTheme { ConnectScreen(model.state.collectAsStateWithLifecycle().value, model, {}) } }
        ui.runOnIdle { model.connect("Fixture", "https://panel.example.test:8443") }
        ui.waitUntil(5_000) {
            ui.onAllNodesWithText("Enable mobile pairing on the server").fetchSemanticsNodes().isNotEmpty()
        }
        ui.onNodeWithText("Enable mobile pairing on the server").performScrollTo().assertIsDisplayed()
        ui.onNodeWithText("Update the server suite", substring = true).assertDoesNotExist()
    }

    private fun fixture(reply: (okhttp3.Request) -> Pair<Int, String>) = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
        val request = chain.request()
        val (status, body) = reply(request)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture")
            .code(status).body(body.toResponseBody()).build()
    }.build())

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
            assertTrue(DeviceStore(ui.activity).useLocalOwner())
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
