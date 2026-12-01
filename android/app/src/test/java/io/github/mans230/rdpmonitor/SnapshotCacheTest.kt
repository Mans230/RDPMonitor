package io.github.mans230.rdpmonitor

import android.content.Context
import android.util.Base64
import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.core.storage.DeviceStore
import io.github.mans230.rdpmonitor.core.storage.SnapshotCipher
import io.github.mans230.rdpmonitor.core.storage.SnapshotStore
import java.util.UUID
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** A reversible stand-in for AES-GCM; the test can assert the store itself never writes plaintext. */
private class TestAadCipher : SnapshotCipher {
    override fun encrypt(aad: ByteArray, plaintext: ByteArray): ByteArray =
        aad + byteArrayOf(0) + ByteArray(plaintext.size) { (plaintext[it] + 1).toByte() }

    override fun decrypt(aad: ByteArray, data: ByteArray): ByteArray {
        check(data.size > aad.size && data[aad.size].toInt() == 0 && data.copyOfRange(0, aad.size).contentEquals(aad)) {
            "Ciphertext belongs to another profile or origin."
        }
        return ByteArray(data.size - aad.size - 1) { (data[aad.size + 1 + it] - 1).toByte() }
    }
}

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SnapshotCacheTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val profile = ServerProfile(id = "profile-one", name = "Work", origin = "https://work.tailnet.ts.net")

    private fun snapshot(): Snapshot = Snapshot(
        host = "workstation-".repeat(20), cpu = 37.5, ram = 61.25,
        ramUsed = 4_294_967_296L, ramTotal = 8_589_934_592L,
        downloadBps = 125_000.5, uploadBps = 9_500.0, sessions = 2,
        disks = (1..30).map { DiskRow("disk-$it", it.toDouble(), 1_000L * it, 2_000L * it) },
        processes = (1..200).map { ProcessRow(it, "process-".repeat(12), 1.5, 2_000L * it) },
        history = (1..1_000).map { ResourcePoint(it, 10.0, 20.0) },
        capturedAt = 1_790_000_000_000L,
        cores = 8,
        remoteSessions = listOf(RemoteSession("private-user", "session-name", "id-one", "active")),
        apps = listOf(AppGroup("app", 1.0, 2L, 3, 4.0, 5.0)),
        network = NetworkTelemetry(1L, 2L, NetworkStatus.Measured, emptyList()),
        liveHistory = listOf(ResourcePoint(0, 1.0, 2.0)),
    )

    private fun freshStore() = SnapshotStore(app, TestAadCipher())

    @Before fun resetIdentity() {
        app.getSharedPreferences("app_identity", Context.MODE_PRIVATE).edit().clear().commit()
    }

    @Test fun roundtripKeepsOnlyTheBoundedReadingFields() {
        val store = freshStore()
        store.save(profile, snapshot())
        val loaded = requireNotNull(store.load(profile))
        assertEquals(37.5, loaded.cpu!!, 0.0)
        assertEquals(61.25, loaded.ram!!, 0.0)
        assertEquals(4_294_967_296L, loaded.ramUsed!!)
        assertEquals(8_589_934_592L, loaded.ramTotal!!)
        assertEquals(125_000.5, loaded.downloadBps!!, 0.0)
        assertEquals(9_500.0, loaded.uploadBps!!, 0.0)
        assertEquals(2, loaded.sessions)
        assertEquals(1_790_000_000_000L, loaded.capturedAt)
        assertEquals(120, loaded.host.length)
        assertEquals(16, loaded.disks.size)
        assertEquals(40, loaded.processes.size)
        assertEquals(240, loaded.history.size)
        assertTrue(loaded.disks.all { it.name.length <= 80 })
        assertTrue(loaded.processes.all { it.name.length <= 80 })
        assertEquals(761, loaded.history.first().secondsAgo) // takeLast(240) keeps the newest samples
        // Live-only payloads are not persisted and cannot be replayed as current readings.
        assertNull(loaded.network)
        assertNull(loaded.apps)
        assertTrue(loaded.liveHistory.isEmpty())
        assertTrue(loaded.remoteSessions.isEmpty())
    }

    @Test fun entriesAreBoundToTheExactProfileOriginAndAccount() {
        val store = freshStore()
        store.save(profile, snapshot())
        assertNotNull(store.load(profile))
        assertNull("Another profile id must not read this entry", store.load(profile.copy(id = UUID.randomUUID().toString())))
        assertNull("Another origin must not read this entry", store.load(profile.copy(origin = "https://other.tailnet.ts.net")))
        // A mismatched origin consumes the entry, so write it again before the account checks.
        store.save(profile, snapshot())

        app.getSharedPreferences("app_identity", Context.MODE_PRIVATE).edit()
            .putString("connector_owner", "account-b").commit()
        assertNull("Another signed-in account must not read this entry", freshStore().load(profile))
        app.getSharedPreferences("app_identity", Context.MODE_PRIVATE).edit()
            .putString("connector_owner", "private").commit()
        assertNotNull("The owning account still reads its entry", freshStore().load(profile))
    }

    @Test fun ciphertextCopiedToAnotherAccountIsRejected() {
        val store = freshStore()
        store.save(profile, snapshot())
        val key = "snapshot:${profile.id}"
        val source = app.getSharedPreferences("encrypted_snapshots", Context.MODE_PRIVATE).getString(key, null)!!
        val suffix = java.security.MessageDigest.getInstance("SHA-256").digest("account-b".toByteArray())
            .joinToString("") { "%02x".format(it) }
        val target = app.getSharedPreferences("encrypted_snapshots.$suffix", Context.MODE_PRIVATE)
        target.edit().putString(key, source).commit()
        val identity = app.getSharedPreferences("app_identity", Context.MODE_PRIVATE)
        identity.edit().putString("connector_owner", "account-b").commit()
        assertNull(freshStore().load(profile))
        assertNull(target.getString(key, null))
        identity.edit().putString("connector_owner", "private").commit()
        assertNotNull(freshStore().load(profile))
    }

    @Test fun ciphertextCopiedToAnotherProfileIsRejectedAndRemoved() {
        val store = freshStore()
        val other = ServerProfile(id = "profile-two", name = "Home", origin = "https://home.tailnet.ts.net")
        store.save(profile, snapshot())
        store.save(other, snapshot().copy(host = "home-host"))
        val prefs = app.getSharedPreferences("encrypted_snapshots", Context.MODE_PRIVATE)
        val source = prefs.getString("snapshot:${profile.id}", null)!!
        prefs.edit().putString("snapshot:${other.id}", source).commit()

        assertNull(store.load(other))
        assertNull("A rejected ciphertext is deleted, not retried", prefs.getString("snapshot:${other.id}", null))
        // The encrypted preference never contains the plaintext host or process names.
        val sealed = String(Base64.decode(source, Base64.NO_WRAP), Charsets.ISO_8859_1)
        assertFalse(sealed.contains("workstation"))
        assertFalse(sealed.contains("process-"))
    }

    @Test fun clearRemovesOneProfileAndClearAllRemovesTheAccountCache() {
        val store = freshStore()
        val other = ServerProfile(id = "profile-two", name = "Home", origin = "https://home.tailnet.ts.net")
        store.save(profile, snapshot())
        store.save(other, snapshot())
        store.clear(profile.id)
        assertNull(store.load(profile))
        assertNotNull(store.load(other))
        store.clearAll()
        assertNull(store.load(other))
    }

    @Test fun removingASavedProfileOrSigningOutClearsItsCache() {
        app.getSharedPreferences("app_identity", Context.MODE_PRIVATE).edit()
            .putString("subject", "owner-a").putString("connector_owner", "owner-a").commit()
        val store = freshStore()
        val saved = ServerProfile(id = "owned", name = "Work", origin = "https://work.tailnet.ts.net")
        DeviceStore(app).save(saved)
        store.save(saved, snapshot())
        val model = RdpViewModel(app, PanelApi(), store)

        model.remove(saved)
        assertNull("Removing a saved server forgets its reading", store.load(saved))

        DeviceStore(app).save(saved)
        store.save(saved, snapshot())
        assertTrue(model.signOutApp())
        assertNull("Signing out forgets every cached reading for this account", store.load(saved))
    }
}
