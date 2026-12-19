package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.core.network.*
import kotlinx.coroutines.runBlocking
import okhttp3.*
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Test

class NetworkProbeApiTest {
    private val profile = ServerProfile(name = "Fixture", origin = "https://pc.fixture.ts.net")
    private val stats = """{"hostname":"fixture","ts":1100,"cpu":{},"ram":{},
        "network":{"status":"measured","sampled_at":1100,"as_of":1100,
          "adapters":[{"name":"eth0","up":10.5,"down":20.0,"link_up":true}],"points":[]}}"""

    @Test fun deniedOrUnsupportedProbeLeavesStatsAvailableInBothMobileScopes() = runBlocking {
        for (scope in listOf("monitoring:read", "administration")) {
            for (status in listOf(403, 404, 501)) {
                val session = session(scope)
                val paths = mutableListOf<String>()
                val api = fixture { request ->
                    paths += request.url.encodedPath
                    assertEquals(session.cookie, request.header("Cookie"))
                    when (request.url.encodedPath) {
                        "/api/stats" -> 200 to stats
                        "/api/network" -> {
                            assertEquals("1100.000", request.url.queryParameter("since"))
                            status to """{"error":"unavailable"}"""
                        }
                        else -> error("Unexpected request: ${request.url.encodedPath}")
                    }
                }
                val before = api.snapshot(profile, session) as DataResult.Ready
                assertEquals(NetworkProbeResult.Unsupported, api.networkProbe(profile, session, 1_100_000))
                val after = api.snapshot(profile, session) as DataResult.Ready
                assertEquals(before.value, after.value)
                assertEquals(20.0, after.value.adapters!!.single().downloadBps!!, 0.0)
                assertEquals(listOf("/api/stats", "/api/network", "/api/stats"), paths)
            }
        }
    }

    @Test fun actual401StillReportsExpiredAuthentication() = runBlocking {
        val api = fixture { 401 to "{}" }
        val result = api.networkProbe(profile, session()) as NetworkProbeResult.Failed
        assertEquals(NetworkProbeFailureKind.AuthExpired, result.failure.kind)
        assertEquals(401, result.failure.httpStatus)
        assertEquals(DataResult.SignInRequired, api.snapshot(profile, session()))
    }

    @Test fun supportedProbeStillReturnsTelemetry() = runBlocking {
        val api = fixture { 200 to stats }
        val result = api.networkProbe(profile, session()) as NetworkProbeResult.Ready
        assertEquals(NetworkStatus.Measured, result.sample.telemetry!!.status)
        assertEquals(20.0, result.sample.adapters!!.single().downloadBps!!, 0.0)
    }

    private fun session(scope: String = "monitoring:read") = AppSession(profile.id, profile.origin,
        "rdpwc_session=isolated-fixture", "fixture-csrf", "fixture", Long.MAX_VALUE, scope = scope)

    private fun fixture(respond: (Request) -> Pair<Int, String>) = PanelApi(OkHttpClient.Builder()
        .addInterceptor { chain ->
            val request = chain.request()
            val (status, body) = respond(request)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(status)
                .message("Fixture").body(body.toResponseBody()).build()
        }.build())
}
