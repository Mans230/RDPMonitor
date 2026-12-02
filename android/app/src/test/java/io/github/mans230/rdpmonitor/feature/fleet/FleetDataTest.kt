package io.github.mans230.rdpmonitor.feature.fleet

import android.content.Context
import io.github.mans230.rdpmonitor.core.model.AppSession
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.model.Snapshot
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.core.storage.SnapshotCipher
import io.github.mans230.rdpmonitor.core.storage.SnapshotStore
import io.github.mans230.rdpmonitor.RdpViewModel
import io.github.mans230.rdpmonitor.readingTimestamp
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class FleetDataTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val alpha = ServerProfile("one", "alpha", "https://a.example.test")
    private val beta = ServerProfile("two", "Beta", "https://b.example.test")
    private val now = 1_790_000_000_000L
    private fun session(profile: ServerProfile) = AppSession(profile.id, profile.origin, "fixture", "", "fixture", now + 60_000)
    private fun sample(cpu: Double) = Snapshot("host", cpu, null, null, null, null, null, null,
        emptyList(), emptyList(), emptyList(), now)

    private fun selectOwner(owner: String) {
        app.getSharedPreferences("app_identity", Context.MODE_PRIVATE).edit()
            .putString("connector_owner", owner).putString("subject", owner).commit()
    }

    private fun snapshotPrefs(owner: String) = app.getSharedPreferences("encrypted_snapshots." +
        MessageDigest.getInstance("SHA-256").digest(owner.toByteArray()).joinToString("") { "%02x".format(it) }, Context.MODE_PRIVATE)

    @Test fun copiedCiphertextCannotPopulateAnotherProfileOrAccountCard() {
        val snapshots = SnapshotStore(app, JvmSnapshotCipher())
        val devices = DeviceStore(app)
        fun load(owner: String) = fleetCards(devices.profiles(owner), now, ::session,
            { snapshots.loadCached(it, owner) }, { null })

        selectOwner("first")
        devices.save(beta)
        devices.save(alpha)
        snapshots.save(alpha, sample(21.0))
        snapshots.save(beta, sample(83.0))
        assertEquals(listOf(21.0, 83.0), load("first").map { it.reading?.cpu })

        val original = snapshotPrefs("first").getString("snapshot:${alpha.id}", null)!!
        snapshotPrefs("first").edit().putString("snapshot:${beta.id}", original).commit()
        assertEquals(listOf(21.0, null), load("first").map { it.reading?.cpu })

        selectOwner("second")
        devices.save(alpha.copy(name = "Second workspace"))
        snapshots.save(alpha, sample(4.0))
        assertEquals(4.0, load("second").single().reading?.cpu)
        snapshotPrefs("second").edit().putString("snapshot:${alpha.id}", original).commit()
        assertNull(load("second").single().reading)
        assertEquals(21.0, load("first").first().reading?.cpu)
    }

    @Test fun inactiveOwnerCannotLoadAnyFleetProfiles() = runBlocking {
        selectOwner("first")
        DeviceStore(app).save(alpha)
        val model = RdpViewModel(app, PanelApi(), SnapshotStore(app, JvmSnapshotCipher()))
        assertEquals(alpha, model.loadFleet("first")?.single()?.profile)
        selectOwner("second")
        assertNull(model.loadFleet("first"))
        assertTrue(model.loadFleet("second")!!.isEmpty())
        app.getSharedPreferences("app_identity", Context.MODE_PRIVATE).edit().remove("subject").commit()
        assertNull(model.loadFleet("second"))
    }

    @Test fun signedOutCardsDoNotReadCachedMeasurementsOrIncidents() {
        for (invalid in listOf(null, session(alpha).copy(expiresAt = now), session(beta),
            session(alpha).copy(origin = beta.origin), session(alpha).copy(scope = "other"))) {
            val card = fleetCards(listOf(alpha), now, { invalid },
                { error("Signed-out card tried to read a cached sample") },
                { error("Signed-out card tried to read alert history") }).single()
            assertFalse(card.signedInAt(now))
            assertNull(card.reading)
            assertNull(card.alerts)
        }
    }

    @Test fun cardsSortByCaseInsensitiveDisplayNameThenOrigin() {
        val alphaOtherOrigin = alpha.copy(id = "three", name = "ALPHA", origin = "https://z.example.test")
        val cards = fleetCards(listOf(beta, alphaOtherOrigin, alpha), now, { null }, { null }, { null })
        assertEquals(listOf(alpha, alphaOtherOrigin, beta), cards.map { it.profile })
    }

    @Test fun cachedReadingPreservesTimeAndBecomesStaleAtDeadlineOrOnTransportFailure() {
        val reading = FleetReading(0.0, null, emptyList(), now)
        val stamp = readingTimestamp(now)
        assertEquals("Cached reading · Last reading: $stamp", fleetReadingLabel(reading, now + FLEET_STALE_MILLIS - 1, false))
        assertEquals("Stale cached reading · Last reading: $stamp", fleetReadingLabel(reading, now + FLEET_STALE_MILLIS, false))
        assertEquals("Stale cached reading · Last reading: $stamp", fleetReadingLabel(reading, now, true))
    }
}

private class JvmSnapshotCipher : SnapshotCipher {
    private val key = SecretKeySpec(ByteArray(32), "AES")
    override fun encrypt(aad: ByteArray, plaintext: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, key)
        updateAAD(aad)
        iv + doFinal(plaintext)
    }
    override fun decrypt(aad: ByteArray, data: ByteArray): ByteArray = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, data, 0, 12))
        updateAAD(aad)
        doFinal(data, 12, data.size - 12)
    }
}
