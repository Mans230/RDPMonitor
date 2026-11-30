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

    private fun reply(request: Request, code: Int) = Response.Builder().request(request)
        .protocol(Protocol.HTTP_1_1).message("Fixture").code(code)
}
