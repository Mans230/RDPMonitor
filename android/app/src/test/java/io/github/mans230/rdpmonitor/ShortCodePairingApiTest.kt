package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.DataResult
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.network.PanelApi
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class ShortCodePairingApiTest {
    private val profile = ServerProfile(name = "Fixture", origin = "https://pc.fixture.ts.net")
    private val requestId = "r".repeat(43)
    private val code = "c".repeat(43)
    private val redirect = "io.github.mans230.rdpmonitor://auth/callback"

    @Test fun pollingAndExchangeUseTheOriginalPkceVerifier() = runBlocking {
        var challenge: String? = null
        var polls = 0
        var verifier: String? = null
        val api = fixture { request, data ->
            when (request.url.encodedPath) {
                "/api/mobile/v1/code/start" -> {
                    assertEquals(setOf("code_challenge", "code_challenge_method", "redirect_uri"), data.keys)
                    assertEquals("S256", data.text("code_challenge_method"))
                    assertEquals(redirect, data.text("redirect_uri"))
                    challenge = data.text("code_challenge")
                    reply(request, 201, launchBody())
                }
                "/api/mobile/v1/code/status" -> {
                    assertEquals(setOf("request", "code_verifier"), data.keys)
                    assertEquals(requestId, data.text("request"))
                    val submitted = data.text("code_verifier")
                    assertEquals(challenge, Base64.getUrlEncoder().withoutPadding().encodeToString(
                        MessageDigest.getInstance("SHA-256").digest(submitted.toByteArray(Charsets.US_ASCII))))
                    verifier = submitted
                    reply(request, 200, if (++polls == 1) """{"status":"pending"}"""
                        else """{"status":"approved","code":"$code"}""")
                }
                "/api/mobile/v1/exchange" -> {
                    assertEquals(setOf("code", "code_verifier", "redirect_uri"), data.keys)
                    assertEquals(code, data.text("code"))
                    assertEquals(verifier, data.text("code_verifier"))
                    assertEquals(redirect, data.text("redirect_uri"))
                    reply(request, 200, """{"scope":"monitoring:read","csrf":"fixture-csrf-token"}""")
                        .newBuilder().header("Set-Cookie", "rdpwc_session=fixture; Secure; HttpOnly").build()
                }
                else -> error("Unexpected route")
            }
        }
        val launch = (api.beginShortCodePairing(profile) as DataResult.Ready).value
        assertEquals("ABCD-1234", launch.confirmationCode)
        assertEquals(300, launch.expiresIn)
        assertNull((api.shortCodeStatus(launch) as DataResult.Ready).value)
        val approved = requireNotNull((api.shortCodeStatus(launch) as DataResult.Ready).value)
        assertEquals("monitoring:read", (api.exchange(approved) as DataResult.Ready).value.scope)
    }

    @Test fun lostApprovalResponseRetriesTheSameRequest() = runBlocking {
        var first: JsonObject? = null
        val api = fixture { request, data ->
            when {
                request.url.encodedPath.endsWith("/start") -> reply(request, 201, launchBody())
                first == null -> {
                    first = data
                    throw java.io.EOFException("fixture response dropped")
                }
                else -> {
                    assertEquals(first, data)
                    reply(request, 200, """{"status":"approved","code":"$code"}""")
                }
            }
        }
        val launch = (api.beginShortCodePairing(profile) as DataResult.Ready).value
        assertEquals(code, (api.shortCodeStatus(launch) as DataResult.Ready).value?.code)
    }

    @Test fun olderServerCanFallBackToBrowserPairing() = runBlocking {
        val api = fixture { request, _ -> reply(request, 404, "") }
        assertEquals(DataResult.PairingUnavailable, api.beginShortCodePairing(profile))
    }

    @Test fun malformedStartRepliesAndApprovalCodesFailClosed() = runBlocking {
        for (body in listOf(launchBody(id = "too_short"), launchBody(id = "$requestId?bad"),
            launchBody(confirmationCode = "abcd-1234"), launchBody(expires = "301"), launchBody(expires = "0"),
            launchBody(expires = "\"300\""))) {
            val api = fixture { request, _ -> reply(request, 201, body) }
            assertTrue(api.beginShortCodePairing(profile) is DataResult.Failed)
        }
        val api = fixture { request, _ ->
            if (request.url.encodedPath.endsWith("/start")) reply(request, 201, launchBody())
            else reply(request, 200, """{"status":"approved","code":"secret/invalid"}""")
        }
        val launch = (api.beginShortCodePairing(profile) as DataResult.Ready).value
        val failure = api.shortCodeStatus(launch) as DataResult.Failed
        assertFalse(failure.message.contains("secret"))
    }

    private fun launchBody(id: String = requestId, confirmationCode: String = "ABCD-1234", expires: String = "300") =
        """{"request":"$id","confirmation_code":"$confirmationCode","expires_in":$expires}"""

    private fun fixture(respond: (Request, JsonObject) -> Response) = PanelApi(OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            assertEquals("POST", request.method)
            assertEquals(profile.origin, request.header("Origin"))
            assertEquals(profile.origin.removePrefix("https://"), request.url.host)
            assertNull(request.url.query)
            assertNull(request.header("Cookie"))
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            respond(request, Json.parseToJsonElement(body).jsonObject)
        }.build())

    private fun reply(request: Request, status: Int, body: String) = Response.Builder().request(request)
        .protocol(Protocol.HTTP_1_1).message("Fixture").code(status).body(body.toResponseBody()).build()

    private fun JsonObject.text(name: String) = getValue(name).jsonPrimitive.content
}
