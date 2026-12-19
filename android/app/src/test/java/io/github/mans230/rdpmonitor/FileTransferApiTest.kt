package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.core.network.*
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

    @Test fun localExpiryDoesNotBlockTheRequestAndAReal401StillSignsOut() = runBlocking {
        var requests = 0
        val expired = session.copy(expiresAt = 1)
        val client = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            requests++
            reply(chain.request(), 401).body("{}".toResponseBody()).build()
        }.build()).FilesConnection(profile) { expired }
        assertEquals(DataResult.SignInRequired, client.limits())
        assertEquals(1, requests)
    }

    @Test fun desktopAddressOnlyUsesSelectedPrivateServerAndReportedPort() {
        assertEquals("pc.fixture.ts.net:3390", privateDesktopAddress(profile.origin, 3390))
        assertNull(privateDesktopAddress(profile.origin, null))
        assertNull(privateDesktopAddress(profile.origin, 65536))
        assertNull(privateDesktopAddress("https://pc.fixture.ts.net?host=bad.example", 3389))
        assertEquals("panel.example.net:3389", privateDesktopAddress("https://panel.example.net:9443", 3389))
    }

    /** The panel's advertised limits and listing are read as sent; rows this client cannot address are dropped. */
    @Test fun limitsAndListingKeepThePanelStateVisible() = runBlocking {
        val requests = mutableListOf<Request>()
        val client = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request
            val response = reply(request, 200)
            response.body(when (request.url.encodedPath) {
                "/api/files/v1/roots" ->
                    """{"roots":[{"id":"transfer","name":"Transfer folder","can_upload":false}],"max_bytes":134217728,"chunk_bytes":1048576}"""
                else ->
                    """{"entries":[{"name":"sub","path":"sub","kind":"folder","size":null,"etag":null},{"name":"note.txt","path":"note.txt","kind":"file","size":6,"etag":null},{"name":"stray","path":"elsewhere/stray","kind":"file","size":1,"etag":"x"}],"next_cursor":"sub"}"""
            }.toResponseBody())
            response.build()
        }.build()).FilesConnection(profile) { session }

        assertEquals(DataResult.Ready(TransferLimits(listOf(TransferRoot("transfer", "Transfer folder", false)),
            134_217_728L, 1_048_576)), client.limits())
        assertEquals(DataResult.Ready(TransferPage(listOf(
            TransferEntry("sub", "sub", true, null, null),
            TransferEntry("note.txt", "note.txt", false, 6, null)), "sub")),
            client.folder("transfer", "", null))
        assertEquals("transfer", requests.last().url.queryParameter("root"))
        assertEquals("", requests.last().url.queryParameter("path"))
    }

    /** Starting an upload sends the panel's create body with this session's origin and CSRF token. */
    @Test fun startingAnUploadUsesThePanelsIdAndReceipt() = runBlocking {
        val id = "FixtureUpload1234"
        val client = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("POST", request.method)
            assertEquals("/api/files/v1/uploads", request.url.encodedPath)
            assertEquals(profile.origin, request.header("Origin"))
            assertEquals(session.csrf, request.header("X-CSRF-Token"))
            assertEquals("""{"root":"transfer","path":"nested","name":"my file.txt","size":6}""",
                Buffer().also { request.body!!.writeTo(it) }.readUtf8())
            reply(request, 201).body("""{"id":"$id","offset":0,"complete":false}""".toResponseBody()).build()
        }.build()).FilesConnection(profile) { session }
        assertEquals(DataResult.Ready(StartedUpload(id, RemoteUpload(0, false))),
            client.startUpload("transfer", "nested", "my file.txt", 6))
    }

    /** A whole advertised chunk travels as one request; a larger one never leaves the device. */
    @Test fun aWholeChunkTravelsAndALargerOneNeverLeavesTheDevice() = runBlocking {
        val id = "FixtureUpload1234"
        val sent = mutableListOf<Long>()
        val client = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("PUT", request.method)
            assertEquals("/api/files/v1/uploads/$id", request.url.encodedPath)
            assertEquals("0", request.header("X-RDP-Offset"))
            val length = request.body!!.contentLength()
            sent += length
            reply(request, 200).body("""{"offset":$length,"complete":false}""".toResponseBody()).build()
        }.build()).FilesConnection(profile) { session }

        val chunk = ByteArray(1_048_576)
        assertEquals(DataResult.Ready(RemoteUpload(1_048_576, false)), client.uploadChunk(id, 0, chunk, chunk.size))
        assertEquals(listOf(1_048_576L), sent)
        val oversized = ByteArray(1_048_576 + 1)
        assertTrue(client.uploadChunk(id, 0, oversized, oversized.size) is DataResult.Failed)
        assertEquals(listOf(1_048_576L), sent)
    }

    /** A resume trusts only the panel's receipt; a record the panel dropped is unavailable, never complete. */
    @Test fun aResumeReadsThePanelsReceiptOrReportsALostRecord() = runBlocking {
        val id = "FixtureUpload1234"
        assertEquals(DataResult.Ready(RemoteUpload(786_432, false)),
            filesClient(200, """{"offset":786432,"complete":false}""").uploadStatus(id))
        assertEquals(DataResult.PairingUnavailable,
            filesClient(404, """{"error":"Upload not found."}""").uploadStatus(id))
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
        assertEquals(DataResult.Failed("The Windows owner can allow monitoring downloads. Uploads require administration.", accessDenied = true),
            filesClient(403, scope = "monitoring:read").limits())
        assertEquals(DataResult.Failed("Windows denied access. Check its file-transfer permissions.", accessDenied = true),
            filesClient(403).limits())
    }

    private fun reply(request: Request, code: Int) = Response.Builder().request(request)
        .protocol(Protocol.HTTP_1_1).message("Fixture").code(code)

    @Test fun deniedOptionalEndpointsDoNotInvalidateASession() = runBlocking {
        for (code in listOf(401, 403)) {
            val api = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
                reply(chain.request(), code).body("{}".toResponseBody()).build()
            }.build())
            val search = api.search(profile, session, "test")
            val network = api.networkProbe(profile, session)
            if (code == 401) {
                assertEquals(DataResult.SignInRequired, search)
                assertEquals(NetworkProbeFailureKind.AuthExpired, (network as NetworkProbeResult.Failed).failure.kind)
            } else {
                assertTrue(search is DataResult.Failed)
                assertEquals(NetworkProbeResult.Unsupported, network)
            }
        }
    }
}
