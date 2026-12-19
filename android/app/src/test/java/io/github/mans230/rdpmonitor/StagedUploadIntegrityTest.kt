package io.github.mans230.rdpmonitor

import android.net.Uri
import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.feature.files.*
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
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
class StagedUploadIntegrityTest {
    @get:Rule val folder = TemporaryFolder()
    private val profile = ServerProfile(name = "Fixture", origin = "https://pc.fixture.ts.net")
    private val session = AppSession(profile.id, profile.origin, "rdpwc_session=fixture", "fixture-csrf-token",
        "owner", Long.MAX_VALUE, scope = "administration")
    private val root = TransferRoot("transfer", "Transfer folder", true)
    private val limits = TransferLimits(listOf(root), 100L, 3)

    private fun task(temp: File) = Transfer.Upload(temp, root, "", Uri.EMPTY).apply { name = "note.bin" }

    private fun connection(onRequest: (Request) -> Pair<Int, String>) =
        PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (status, body) = onRequest(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status).message("Fixture")
                .body(body.toResponseBody()).build()
        }.build()).FilesConnection(profile) { session }

    @Test fun missingStagedFileOnRetryFailsWithoutStartingAnEmptyUpload() = runBlocking {
        val temp = folder.newFile().also { it.writeBytes(byteArrayOf(1, 2, 3, 4, 5)) }
        assertTrue(temp.delete())
        val requests = mutableListOf<String>()
        val client = connection { request ->
            requests += request.method
            201 to """{"id":"FreshRecord12345","offset":0,"complete":true}"""
        }
        val result = upload(client, RuntimeEnvironment.getApplication().contentResolver, task(temp), limits,
            MutableStateFlow(Progress()))
        assertEquals(DataResult.Failed("The staged upload is missing. Select the file again."), result)
        assertTrue(requests.isEmpty())
    }

    @Test fun truncatedStagedFileOnRetryFailsInsteadOfFinishingEmpty() = runBlocking {
        val temp = folder.newFile().also { it.writeBytes(byteArrayOf(1, 2, 3, 4, 5)) }
        val uploadTask = task(temp)
        val first = upload(connection { 503 to "{}" },
            RuntimeEnvironment.getApplication().contentResolver, uploadTask, limits, MutableStateFlow(Progress()))
        assertTrue(first is DataResult.Failed)
        assertEquals(5L, uploadTask.stagedSize)

        temp.writeBytes(ByteArray(0))
        val requests = mutableListOf<String>()
        val retry = connection { request ->
            requests += request.method
            when (request.method) {
                "GET" -> 404 to """{"error":"Upload not found."}"""
                else -> 201 to """{"id":"FreshRecord12345","offset":0,"complete":true}"""
            }
        }
        val result = upload(retry, RuntimeEnvironment.getApplication().contentResolver, uploadTask, limits,
            MutableStateFlow(Progress()))
        assertEquals(DataResult.Failed("The staged upload is incomplete. Select the file again."), result)
        assertTrue(requests.isEmpty())
    }

    @Test fun legitimatelyEmptyStagedFileStillUploads() = runBlocking {
        val temp = folder.newFile()
        val uploadTask = task(temp)
        val requests = mutableListOf<String>()
        val client = connection { request ->
            requests += request.method
            201 to """{"id":"FreshRecord12345","offset":0,"complete":true}"""
        }
        val progress = MutableStateFlow(Progress())
        assertEquals(DataResult.Ready(Unit),
            upload(client, RuntimeEnvironment.getApplication().contentResolver, uploadTask, limits, progress))
        assertEquals(listOf("POST"), requests)
        assertEquals(0L, uploadTask.stagedSize)
        assertEquals(Progress(0, 0), progress.value)
    }
}
