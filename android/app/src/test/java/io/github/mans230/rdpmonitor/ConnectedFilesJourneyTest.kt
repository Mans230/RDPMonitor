package io.github.mans230.rdpmonitor

import android.graphics.Bitmap
import android.graphics.Canvas
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.ui.Modifier
import io.github.mans230.rdpmonitor.ui.theme.Ground
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.feature.files.ConnectedFiles
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/** Real screen + API adapter; only HTTP transport is replaced, with no production credentials. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w390dp-h844dp-mdpi")
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class ConnectedFilesJourneyTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()
    private val profile = ServerProfile(id = "files-fixture", name = "Fixture", origin = "https://files.fixture.ts.net")

    private fun start(admin: Boolean = true, status: Int = 200,
                      folderStatus: Int = status, paged: Boolean = false, offlineFirst: Boolean = false,
                      onSignIn: () -> Unit = {}, onAdministration: () -> Unit = {}): AtomicInteger {
        val requests = AtomicInteger()
        val session = AppSession(profile.id, profile.origin, "rdpwc_session=TEST", "TEST-CSRF", "owner",
            Long.MAX_VALUE, scope = if (admin) "administration" else "monitoring:read")
        val api = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            if (requests.incrementAndGet() == 1 && offlineFirst) throw java.net.UnknownHostException()
            val request = chain.request()
            check(request.method == "GET") // Viewing/retrying the page never performs a mutation.
            val body = if (request.url.encodedPath.endsWith("/roots"))
                """{"roots":[{"id":"transfer","name":"Transfer folder","can_upload":$admin}],"max_bytes":10000,"chunk_bytes":1024}"""
            else if (paged && request.url.queryParameter("cursor") == null)
                """{"entries":[{"name":"first.txt","path":"first.txt","kind":"file","size":1}],"next_cursor":"more"}"""
            else """{"entries":[{"name":"note.txt","path":"note.txt","kind":"file","size":6,"etag":null}],"next_cursor":null}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(if (request.url.encodedPath.endsWith("/roots")) status else folderStatus).message("Fixture")
                .body(body.toResponseBody()).build()
        }.build())
        val connection = api.FilesConnection(profile) { session }
        ui.setContent {
            RdpTheme {
                Surface(Modifier.fillMaxSize(), color = Ground) {
                    Column { ConnectedFiles(connection, admin, onSignIn, onAdministration) }
                }
            }
        }
        return requests
    }

    private fun await(text: String) {
        ui.waitUntil(10_000) { ui.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    }

    @Test fun enabledReadOnlyConnectionListsFilesWithoutRequestingAdministration() {
        val requests = start(admin = false)
        await("note.txt")
        ui.onNodeWithText("note.txt").assertIsDisplayed()
        ui.onNodeWithText("Upload file").assertDoesNotExist()
        assertEquals(2, requests.get()) // roots + list, no owner escalation to browse.
    }

    @Test fun disabledTransfersExplainServerSetupAndRetryActuallyMakesANewRequest() {
        val requests = start(status = 404)
        await("Transfers unavailable")
        ui.onNodeWithText("On Windows, enable file transfers", substring = true).assertIsDisplayed()
        ui.onNodeWithText("This server has no file-transfer API", substring = true).assertDoesNotExist()
        capture("390-files-disabled")
        ui.onNodeWithText("Check again").performClick()
        ui.waitUntil(10_000) { requests.get() >= 2 }
        await("Transfers unavailable")
        assertEquals(2, requests.get())
    }

    @Test fun deniedAdministrationConnectionHasAnActualSignInRecovery() {
        var signIns = 0
        start(status = 403, onSignIn = { signIns++ })
        await("Check again")
        ui.onNodeWithText("Check its file-transfer permissions", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Sign in again").performClick()
        assertEquals(1, signIns)
        capture("390-files-denied")
    }

    @Test fun deniedMonitoringConnectionExplainsReadPolicyAndProvidesAdministrationApproval() {
        var approvals = 0
        start(admin = false, status = 403, onAdministration = { approvals++ })
        await("Check again")
        ui.onNodeWithText("allow monitoring downloads", substring = true).assertIsDisplayed()
        ui.onNodeWithText("Request administration").performClick()
        assertEquals(1, approvals)
    }

    @Test fun expiredSessionRequiresSignInAndDoesNotPretendTheFeatureIsMissing() {
        var signIns = 0
        start(status = 401, onSignIn = { signIns++ })
        await("Session ended")
        ui.onNodeWithText("Sign in again").performClick()
        assertEquals(1, signIns)
        ui.onNodeWithText("Transfers unavailable").assertDoesNotExist()
    }

    @Test fun serverFailureDoesNotAskForHigherAccess() {
        start(admin = false, status = 503)
        await("Check again")
        ui.onNodeWithText("administration", substring = true, ignoreCase = true).assertDoesNotExist()
        ui.onNodeWithText("Sign in again").assertDoesNotExist()
        capture("390-files-retry")
    }

    @Test fun sessionCanExpireBetweenOpeningFilesAndListingTheFolder() {
        var signIns = 0
        start(folderStatus = 401, onSignIn = { signIns++ })
        await("Sign in again")
        ui.onNodeWithText("Sign in again").performClick()
        assertEquals(1, signIns)
        ui.onNodeWithText("Upload file").assertDoesNotExist()
    }

    @Test fun offlineRetryThenPaginationKeepsEachFileOnceAndRefreshStartsOver() {
        val requests = start(admin = false, paged = true, offlineFirst = true)
        await("Check again")
        ui.onNodeWithText("Request administration").assertDoesNotExist()
        ui.onNodeWithText("Check again").performClick()
        await("first.txt")
        ui.onNodeWithText("Load more").performClick()
        await("note.txt")
        ui.onNodeWithText("first.txt").assertIsDisplayed()
        ui.onNodeWithText("Load more").assertDoesNotExist()
        ui.onNodeWithText("Refresh folder").performClick()
        await("Load more")
        ui.onNodeWithText("note.txt").assertDoesNotExist()
        assertEquals(5, requests.get())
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
