package io.github.mans230.rdpmonitor.alerting

import android.Manifest
import android.app.NotificationManager
import androidx.work.Configuration
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper
import io.github.mans230.rdpmonitor.core.model.AppSession
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/** Isolated HTTP fixtures: no socket, real cookies, or production endpoints. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class PhoneAlertCompatibilityTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val profile = ServerProfile("compat", "Fixture", "https://fixture.example.ts.net")
    private val store get() = DeviceStore(context)
    private val state get() = PhoneAlerts.state(context, profile)

    // Robolectric has no AndroidKeyStore. Exercise real AES-GCM with an ephemeral JVM key.
    private val provider = object : java.security.Provider("AlertFixture", 1.0, "Test only") {
        init { put("KeyStore.AndroidKeyStore", FixtureKeys::class.java.name) }
    }

    @org.junit.After fun releaseKeys() {
        if (java.security.Security.getProvider(provider.name) === provider)
            java.security.Security.removeProvider(provider.name)
    }

    @Before fun prepare() {
        check(java.security.Security.addProvider(provider) > 0)
        shadowOf(context).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        WorkManagerTestInitHelper.initializeTestWorkManager(context,
            Configuration.Builder().setExecutor(SynchronousExecutor()).build())
        assertTrue(store.useLocalOwner())
        store.save(profile)
        // A locally elapsed idle deadline is not proof of server-side expiry.
        store.session(AppSession(profile.id, profile.origin, "fixture=only", "fixture", "fixture", 1))
        PhoneAlerts.prefs(context).edit().clear().commit()
        assertNull(PhoneAlerts.enable(context, profile))
    }

    private fun poll(body: String, code: Int = 200): CheckResult = runBlocking {
        val api = PanelApi(OkHttpClient.Builder().addInterceptor { chain ->
            assertEquals("/api/stats?view=alert-status", chain.request().url.encodedPath + "?" + chain.request().url.encodedQuery)
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                .code(code).message("Fixture").body(body.toResponseBody("application/json".toMediaType())).build()
        }.build())
        PhoneAlerts.check(context) { server, session -> api.document(server, session, "/api/stats?view=alert-status") }
    }

    // Same envelope emitted by webconsole/RDPWebConsole.py:alert_status_projection.
    private val compatible = """{"version":1,"now":1000,"ts":1000,"cpu":99,"ram":20,"disks":{"C:\\":42},"policy":{"cpu":50,"ram":55,"danger":80,"critical":95,"disk":90},"muted":false}"""
    private val legacy = """{"ts":1000,"cpu":{"pct":99},"ram":{"pct":20},"disks":[{"mount":"C:\\","pct":42}],"stale":false}"""

    @Test fun enablingIsPendingUntilTheServerPolicyIsValidated() {
        assertEquals(AlertMonitoring.Pending, state.monitoring)
        assertEquals(0L, state.checked)
        assertTrue(state.message!!.contains("Verifying"))
    }

    @Test fun legacyStatsAreUnsupportedWithoutGuessingThresholdsOrExpiringSession() {
        assertEquals(CheckResult.Failed, poll(legacy))
        assertEquals(AlertMonitoring.Unsupported, state.monitoring)
        assertTrue(state.message!!.contains("Update the private panel"))
        assertEquals(IncidentBook(), state.book)
        assertEquals(0L, state.checked)
        assertNotNull(store.session(profile.id))
        assertTrue(PhoneAlerts.serverEnabled(context, profile))
        assertTrue(context.getSystemService(NotificationManager::class.java).activeNotifications.isEmpty())
    }

    @Test fun compatiblePolicyEvaluatesAndRenewsAnAcceptedLocallyExpiredSession() {
        assertEquals(CheckResult.Checked, poll(compatible))
        assertEquals(AlertMonitoring.Active, state.monitoring)
        assertTrue(state.checked > 0)
        assertEquals(AlertLevel.Critical.name, state.book.active[KEY_RESOURCES]!!.deliveredLevel)
        assertTrue(store.session(profile.id)!!.expiresAt > System.currentTimeMillis())
        assertNull(state.message)
    }

    @Test fun legacyAfterSuccessPausesEvaluationAndRetryRecoversWithoutErasingHistory() {
        poll(compatible)
        val previous = state
        assertEquals(1, PhoneAlerts.summaryItems(context).size)
        assertEquals(CheckResult.Failed, poll(legacy))
        assertEquals(AlertMonitoring.Unsupported, state.monitoring)
        assertEquals(previous.book, state.book)
        assertEquals(previous.checked, state.checked)
        assertTrue(PhoneAlerts.summaryItems(context).isEmpty())
        assertEquals(CheckResult.Checked, poll(compatible))
        assertEquals(AlertMonitoring.Active, state.monitoring)
        assertEquals(previous.book, state.book)
    }

    @Test fun actualUnauthorizedResponseIsDistinctAndReconnectCanRecover() {
        poll(compatible)
        val previous = state.book
        assertEquals(CheckResult.Failed, poll("""{"error":"authentication required"}""", 401))
        assertEquals(AlertMonitoring.SignInRequired, state.monitoring)
        assertTrue(state.message!!.contains("Reconnect"))
        assertEquals(previous, state.book)
        store.session(AppSession(profile.id, profile.origin, "fixture=reconnected", "fixture", "fixture", Long.MAX_VALUE))
        assertEquals(CheckResult.Checked, poll(compatible))
        assertEquals(AlertMonitoring.Active, state.monitoring)
        assertEquals(previous, state.book)
    }

    @Test fun resumingLiveChecksPreservesHistoryButRequiresValidationAgain() {
        poll(compatible)
        val previous = state
        assertNull(PhoneAlerts.enable(context, profile))
        assertEquals(AlertMonitoring.Pending, state.monitoring)
        assertEquals(previous.book, state.book)
        assertEquals(previous.checked, state.checked)
        assertEquals(CheckResult.Checked, poll(compatible))
        assertEquals(previous.book, state.book)
    }

    @Test fun invalidPolicyUnknownVersionAndServerFailureCannotRetainActiveStatus() {
        for ((body, code) in listOf(
            compatible.replace("\"critical\":95", "\"critical\":null") to 200,
            compatible.replace("\"version\":1", "\"version\":2") to 200,
            """{"error":"Alert status unavailable."}""" to 503,
        )) {
            poll(compatible)
            val previous = state
            assertEquals(CheckResult.Failed, poll(body, code))
            assertEquals(AlertMonitoring.Unavailable, state.monitoring)
            assertEquals(previous.book, state.book)
            assertEquals(previous.checked, state.checked)
        }
    }

    @Test fun missingMeasurementsAndServerMuteRemainCompatibleWithoutInventedReadings() {
        assertEquals(CheckResult.Checked, poll(compatible.replace("\"cpu\":99", "\"cpu\":null")
            .replace("\"ram\":20", "\"ram\":null")))
        assertEquals(AlertMonitoring.Active, state.monitoring)
        assertTrue(state.book.active.isEmpty())
        assertEquals(CheckResult.Checked, poll(compatible.replace("\"ts\":1000", "\"ts\":1001")
            .replace("\"muted\":false", "\"muted\":true")))
        assertNull(state.book.active[KEY_RESOURCES]!!.deliveredLevel)
    }
}


class FixtureKeys : java.security.KeyStoreSpi() {
    companion object {
        private val key = javax.crypto.KeyGenerator.getInstance("AES").generateKey()
    }
    override fun engineGetKey(alias: String, password: CharArray?) = key
    override fun engineLoad(stream: java.io.InputStream?, password: CharArray?) = Unit
    override fun engineGetCertificateChain(alias: String): Array<java.security.cert.Certificate>? = null
    override fun engineGetCertificate(alias: String): java.security.cert.Certificate? = null
    override fun engineGetCreationDate(alias: String) = java.util.Date(0)
    override fun engineSetKeyEntry(alias: String, key: java.security.Key, password: CharArray?, chain: Array<java.security.cert.Certificate>?) = error("Read only")
    override fun engineSetKeyEntry(alias: String, key: ByteArray, chain: Array<java.security.cert.Certificate>?) = error("Read only")
    override fun engineSetCertificateEntry(alias: String, cert: java.security.cert.Certificate) = error("Read only")
    override fun engineDeleteEntry(alias: String) = error("Read only")
    override fun engineAliases() = java.util.Collections.enumeration(listOf("rdpmonitor.device-session.v1"))
    override fun engineContainsAlias(alias: String) = alias == "rdpmonitor.device-session.v1"
    override fun engineSize() = 1
    override fun engineIsKeyEntry(alias: String) = engineContainsAlias(alias)
    override fun engineIsCertificateEntry(alias: String) = false
    override fun engineGetCertificateAlias(cert: java.security.cert.Certificate): String? = null
    override fun engineStore(stream: java.io.OutputStream, password: CharArray?) = error("Read only")
}
