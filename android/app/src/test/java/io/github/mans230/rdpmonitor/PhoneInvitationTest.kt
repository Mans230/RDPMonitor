package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.DataResult
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.core.security.BrowserPairing
import io.github.mans230.rdpmonitor.core.security.PhoneInvitation
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.*
import org.junit.Test

class PhoneInvitationTest {
    private val token = "A".repeat(43)
    private val link = "io.github.mans230.rdpmonitor://pair/confirm?host=panel.example.test:8443&invite=$token"

    @Test fun onlyExactPrivatePairingLinksAreAccepted() {
        val invitation = PhoneInvitation.parse(link)
        assertEquals("https://panel.example.test:8443", invitation.origin)
        assertEquals("https://host.tailnet.ts.net", PhoneInvitation.parse(link.replace("panel.example.test:8443", "host.tailnet.ts.net")).origin)
        assertFalse(invitation.toString().contains(token))
        listOf("$link#fragment", "$link&scope=administration", "$link&invite=$token",
            link.replace("panel.example.test:8443", "panel.example.test:65536"),
            link.replace("panel.example.test:8443", "panel.example.test%3A8443"),
            link.replace("panel.example.test:8443", "panel.example.test%2Fevil"),
            link.replace("panel.example.test:8443", "panel.example.test@evil.test"),
            link.replace("pair/confirm", "auth/callback"),
            link.replace("pair/confirm", "owner@pair/confirm"),
            link.replace("pair/confirm", "pair:443/confirm")).forEach {
            assertTrue(runCatching { PhoneInvitation.parse(it) }.isFailure)
        }
    }

    @Test fun claimUsesExistingPkceExchangeAndOnlyAcceptsMonitoring() = runBlocking {
        val invite = PhoneInvitation.parse(link)
        val profile = ServerProfile(name = "Host", origin = invite.origin)
        var challenge: String? = null
        var exchanges = 0
        val code = "B".repeat(43)
        val api = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals(invite.origin, request.header("Origin"))
            assertNull(request.header("Cookie"))
            assertEquals("panel.example.test", request.url.host)
            assertEquals(8443, request.url.port)
            val body = Buffer().also { request.body!!.writeTo(it) }.readUtf8()
            val json = Json.parseToJsonElement(body).jsonObject
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("Fixture")
            when (request.url.encodedPath) {
                "/api/mobile/v1/invitations/claim" -> {
                    assertEquals(token, json.getValue("invitation").jsonPrimitive.content)
                    assertEquals("S256", json.getValue("code_challenge_method").jsonPrimitive.content)
                    assertEquals(BrowserPairing.REDIRECT, json.getValue("redirect_uri").jsonPrimitive.content)
                    challenge = json.getValue("code_challenge").jsonPrimitive.content
                    response.code(201).body("""{"code":"$code"}""".toResponseBody())
                }
                "/api/mobile/v1/exchange" -> {
                    exchanges++
                    assertEquals(code, json.getValue("code").jsonPrimitive.content)
                    assertFalse(body.contains(token))
                    assertEquals(challenge, BrowserPairing.challenge(json.getValue("code_verifier").jsonPrimitive.content))
                    val scope = if (exchanges == 1) "monitoring:read" else "administration"
                    response.code(200).header("Set-Cookie", "rdpwc_session=fixture; Path=/; Secure; HttpOnly")
                        .body("""{"csrf":"fixture-csrf-value","scope":"$scope","actor":"owner","idle_timeout_seconds":1800}""".toResponseBody())
                }
                else -> error("Unexpected request")
            }.build()
        }.build())
        val result = api.claimInvitation(profile, invite) as DataResult.Ready
        assertEquals("monitoring:read", result.value.scope)
        assertEquals(profile.id, result.value.profileId)
        assertTrue(api.claimInvitation(profile, invite) is DataResult.Failed)
    }
}
