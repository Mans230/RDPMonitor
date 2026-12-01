package io.github.mans230.rdpmonitor

import android.net.Uri
import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.feature.files.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UploadRecoveryTest {
    @get:Rule val folder = TemporaryFolder()
    private val profile = ServerProfile(name = "Fixture", origin = "https://pc.fixture.ts.net")
    private val session = AppSession(profile.id, profile.origin, "rdpwc_session=fixture", "fixture-csrf-token",
        "owner", Long.MAX_VALUE, scope = "administration")
    private val root = TransferRoot("transfer", "Transfer folder", true)
    private val limits = TransferLimits(listOf(root), 100L, 3)

    private fun staged() = Transfer.Upload(folder.newFile().also { it.writeBytes(byteArrayOf(1, 2, 3, 4, 5)) },
        root, "", Uri.EMPTY).apply { name = "note.bin"; id = "ExpiredRecord1234" }

    @Test fun expiredRecordRestartsFromTheStagedBytesAndCommitsOnlyAfterAllBytes() = runBlocking {
        val requests = mutableListOf<String>()
        val bytes = Buffer()
        val client = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.method
            val (status, body) = when (request.method) {
                "GET" -> 404 to """{"error":"Upload not found."}"""
                "POST" -> 201 to """{"id":"FreshRecord12345","offset":0,"complete":false}"""
                else -> {
                    assertEquals("/api/files/v1/uploads/FreshRecord12345", request.url.encodedPath)
                    assertEquals(bytes.size.toString(), request.header("X-RDP-Offset"))
                    request.body!!.writeTo(bytes)
                    200 to """{"offset":${bytes.size},"complete":${bytes.size == 5L}}"""
                }
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                .body(body.toResponseBody()).build()
        }.build()).FilesConnection(profile) { session }
        val task = staged()
        val progress = MutableStateFlow(Progress())
        assertEquals(DataResult.Ready(Unit), upload(client, RuntimeEnvironment.getApplication().contentResolver, task, limits, progress))
        assertEquals(listOf("GET", "POST", "PUT", "PUT"), requests)
        assertArrayEquals(task.temp.readBytes(), bytes.readByteArray())
        assertEquals("FreshRecord12345", task.id)
        assertEquals(Progress(5, 5), progress.value)
    }

    @Test fun expiredSessionRequiresSignInAndNeverStartsAnotherUpload() = runBlocking {
        var requests = 0
        val client = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            assertEquals("GET", chain.request().method)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(401).message("Fixture")
                .body("{}".toResponseBody()).build()
        }.build()).FilesConnection(profile) { session }
        val task = staged()
        assertEquals(DataResult.SignInRequired,
            upload(client, RuntimeEnvironment.getApplication().contentResolver, task, limits, MutableStateFlow(Progress())))
        assertEquals(1, requests)
        assertEquals(5L, task.temp.length())
    }
}
