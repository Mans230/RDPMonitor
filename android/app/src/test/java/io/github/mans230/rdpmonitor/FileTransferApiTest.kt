package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.feature.more.privateDesktopAddress
import java.io.File
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class FileTransferApiTest {
    private val profile = ServerProfile(name = "Fixture", origin = "https://pc.fixture.ts.net")
    private val session = AppSession(profile.id, profile.origin, "rdpwc_session=fixture", "fixture-csrf-token",
        "owner", Long.MAX_VALUE, scope = "administration")

    @Test fun downloadResumesAtPersistedByteAndRequiresExactContentRange() = runBlocking {
        val file = File.createTempFile("rdp-fixture", ".part")
        try {
            var requests = 0
            val tag = '"' + "fixture-etag" + '"'
            val client = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                assertEquals("/api/files/v1/download", request.url.encodedPath)
                assertEquals("nested/my file.txt", request.url.queryParameter("path"))
                assertEquals(if (requests == 0) null else tag, request.header("If-Match"))
                var response = reply(request, if (requests == 0) 200 else 206)
                    .header("ETag", tag)
                if (requests == 0) {
                    assertNull(request.header("Range"))
                    response = response.body("part".toResponseBody())
                } else {
                    assertEquals("bytes=4-", request.header("Range"))
                    response = response.header("Content-Range", if (requests == 1) "bytes 0-5/6" else "bytes 4-5/6")
                        .body("12".toResponseBody())
                }
                requests++
                response.build()
            }.build()).FilesConnection(profile) { session }
            val entry = TransferEntry("my file.txt", "nested/my file.txt", false, 6, null)
            var learnedTag: String? = null
            assertTrue(client.download("transfer", entry, file, acceptTag = { learnedTag = it }) {} is DataResult.Failed)
            assertEquals(tag, learnedTag)
            assertEquals("part", file.readText())
            assertTrue(client.download("transfer", entry, file, learnedTag) {} is DataResult.Failed)
            assertEquals("part", file.readText())
            assertTrue(client.download("transfer", entry, file, learnedTag) {} is DataResult.Ready)
            assertEquals("part12", file.readText())
        } finally { file.delete() }
    }

    @Test fun uploadUsesSameOriginCsrfAndTransmitsOnlyTheCurrentChunk() = runBlocking {
        val id = "FixtureUpload1234"
        val client = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("/api/files/v1/uploads/$id", request.url.encodedPath)
            assertEquals(session.cookie, request.header("Cookie"))
            if (request.method == "GET") return@addInterceptor reply(request, 200)
                .body("""{"offset":2,"complete":false}""".toResponseBody()).build()
            assertEquals("PUT", request.method)
            assertEquals(profile.origin, request.header("Origin"))
            assertEquals(session.csrf, request.header("X-CSRF-Token"))
            assertEquals("2", request.header("X-RDP-Offset"))
            assertEquals("ok", Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            reply(request, 200).body("""{"offset":4,"complete":true}""".toResponseBody()).build()
        }.build()).FilesConnection(profile) { session }
        assertEquals(DataResult.Ready(RemoteUpload(2, false)), client.uploadStatus(id))
        assertEquals(DataResult.Ready(RemoteUpload(4, true)), client.uploadChunk(id, 2, "okXX".toByteArray(), 2))
    }

    @Test fun desktopAddressOnlyUsesSelectedPrivateServerAndReportedPort() {
        assertEquals("pc.fixture.ts.net:3390", privateDesktopAddress(profile.origin, 3390))
        assertNull(privateDesktopAddress(profile.origin, null))
        assertNull(privateDesktopAddress(profile.origin, 65536))
        assertNull(privateDesktopAddress("https://pc.fixture.ts.net?host=bad.example", 3389))
        assertNull(privateDesktopAddress("https://public.example", 3389))
    }

    /** One address can answer an old panel, a proxy page or a refused grant; each needs its own state. */
    private fun filesClient(status: Int, body: String? = null, scope: String = "administration") =
        PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            val response = reply(chain.request(), status)
            response.body((body ?: "").toResponseBody(null))
            response.build()
        }.build()).FilesConnection(profile) { session.copy(scope = scope) }

    @Test fun anOlderServerAndAProxyPageAreReportedAsUnsupported() = runBlocking {
        assertEquals(DataResult.PairingUnavailable, filesClient(404).limits())
        assertEquals(DataResult.PairingUnavailable, filesClient(501).limits())
        assertEquals(DataResult.PairingUnavailable, filesClient(200, "<html>Sign in</html>").limits())
        assertEquals(DataResult.PairingUnavailable, filesClient(200, """{"roots":"nope"}""").limits())
    }

    @Test fun aRedirectedTransferRequestAsksForASignIn() = runBlocking {
        assertEquals(DataResult.SignInRequired, filesClient(302).limits())
        assertEquals(DataResult.SignInRequired, filesClient(401).limits())
    }

    @Test fun aRefusedGrantIsToldApartByItsOwnScope() = runBlocking {
        assertEquals(DataResult.Failed("This monitoring connection does not have permission for that file operation."
            + " Approve administration access on Windows to use file transfers."),
            filesClient(403, scope = "monitoring:read").limits())
        assertEquals(DataResult.Failed("This server did not allow that file operation for this connection."),
            filesClient(403).limits())
    }

    private fun reply(request: Request, code: Int) = Response.Builder().request(request)
        .protocol(Protocol.HTTP_1_1).message("Fixture").code(code)
}
