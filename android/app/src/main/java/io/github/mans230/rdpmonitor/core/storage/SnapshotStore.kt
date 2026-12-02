package io.github.mans230.rdpmonitor.core.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.mans230.rdpmonitor.core.model.DiskRow
import io.github.mans230.rdpmonitor.core.model.HISTORY_RETENTION_SECONDS
import io.github.mans230.rdpmonitor.core.model.ProcessRow
import io.github.mans230.rdpmonitor.core.model.ResourcePoint
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.model.Snapshot
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyStore
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/** AES-GCM boundary so a test can prove the store never writes plaintext or lets one profile read another's bytes. */
internal interface SnapshotCipher {
    fun encrypt(aad: ByteArray, plaintext: ByteArray): ByteArray
    fun decrypt(aad: ByteArray, data: ByteArray): ByteArray
}

internal class KeystoreSnapshotCipher : SnapshotCipher {
    private val alias = "rdpmonitor.last-snapshot.v1"

    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }

    override fun encrypt(aad: ByteArray, plaintext: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.ENCRYPT_MODE, key()); updateAAD(aad)
        }
        return cipher.iv + cipher.doFinal(plaintext)
    }

    override fun decrypt(aad: ByteArray, data: ByteArray): ByteArray {
        require(data.size > 28) { "Encrypted snapshot is truncated." }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOfRange(0, 12)))
            updateAAD(aad)
        }
        return cipher.doFinal(data.copyOfRange(12, data.size))
    }
}

/** Only these fields are retained; live telemetry and document payloads are never written to disk. */
internal const val MAX_CACHED_PROCESSES = 40
internal const val MAX_CACHED_DISKS = 16
internal const val MAX_CACHED_HISTORY = 240
internal const val MAX_CACHED_HOST_CHARS = 120
internal const val MAX_CACHED_NAME_CHARS = 80
internal const val MAX_CACHED_CHARS = 64 * 1024

@Serializable
internal data class CachedDisk(val name: String, val usedPercent: Double? = null,
    val freeBytes: Long? = null, val totalBytes: Long? = null)

@Serializable
internal data class CachedProcess(val pid: Int, val name: String, val cpu: Double? = null, val memoryBytes: Long? = null)

@Serializable
internal data class CachedPoint(val secondsAgo: Int, val cpu: Double? = null, val ram: Double? = null)

@Serializable
internal data class CachedSnapshot(
    val profileId: String,
    val origin: String,
    val host: String,
    val cpu: Double? = null,
    val ram: Double? = null,
    val ramUsed: Long? = null,
    val ramTotal: Long? = null,
    val downloadBps: Double? = null,
    val uploadBps: Double? = null,
    val sessions: Int? = null,
    val disks: List<CachedDisk> = emptyList(),
    val processes: List<CachedProcess> = emptyList(),
    val history: List<CachedPoint> = emptyList(),
    val capturedAt: Long,
)

@Serializable
private data class CachedEnvelope(val version: Int = 1, val snapshot: CachedSnapshot)

private fun Double?.percent() = this?.takeIf { it.isFinite() }?.coerceIn(0.0, 100.0)
private fun Double?.rate() = this?.takeIf { it.isFinite() && it >= 0.0 }
private fun Long?.amount() = this?.takeIf { it >= 0 }

internal fun CachedSnapshot.toSnapshot(): Snapshot = Snapshot(
    host = host,
    cpu = cpu,
    ram = ram,
    ramUsed = ramUsed,
    ramTotal = ramTotal,
    downloadBps = downloadBps,
    uploadBps = uploadBps,
    sessions = sessions,
    disks = disks.map { DiskRow(it.name, it.usedPercent, it.freeBytes, it.totalBytes) },
    processes = processes.map { ProcessRow(it.pid, it.name, it.cpu, it.memoryBytes) },
    history = history.map { ResourcePoint(it.secondsAgo, it.cpu, it.ram) },
    capturedAt = capturedAt,
    apps = null,
    processCount = null,
    network = null,
    liveHistory = emptyList(),
)

/** Copies a server sample into the bounded fields the offline cache may retain. */
internal fun boundedCache(profile: ServerProfile, snapshot: Snapshot): CachedSnapshot = CachedSnapshot(
    profileId = profile.id,
    origin = profile.origin,
    host = snapshot.host.take(MAX_CACHED_HOST_CHARS),
    cpu = snapshot.cpu.percent(),
    ram = snapshot.ram.percent(),
    ramUsed = snapshot.ramUsed.amount(),
    ramTotal = snapshot.ramTotal.amount(),
    downloadBps = snapshot.downloadBps.rate(),
    uploadBps = snapshot.uploadBps.rate(),
    sessions = snapshot.sessions?.takeIf { it >= 0 },
    disks = snapshot.disks.take(MAX_CACHED_DISKS).map {
        CachedDisk(it.name.take(MAX_CACHED_NAME_CHARS), it.usedPercent.percent(), it.freeBytes.amount(), it.totalBytes.amount())
    },
    processes = snapshot.processes.take(MAX_CACHED_PROCESSES).map {
        CachedProcess(it.pid, it.name.take(MAX_CACHED_NAME_CHARS), it.cpu.percent(), it.memoryBytes.amount())
    },
    history = snapshot.history.takeLast(MAX_CACHED_HISTORY).map {
        CachedPoint(it.secondsAgo.coerceIn(0, HISTORY_RETENTION_SECONDS), it.cpu.percent(), it.ram.percent())
    },
    capturedAt = snapshot.capturedAt.takeIf { it > 0 } ?: System.currentTimeMillis(),
)

/**
 * Encrypted last-reading cache, one entry per saved profile. The preference namespace follows the
 * signed-in connector owner and the AES-GCM AAD binds the profile id and origin, so a ciphertext
 * copied to another profile, origin or account does not decrypt into readable readings.
 */
class SnapshotStore internal constructor(context: Context, private val cipher: SnapshotCipher) {
    constructor(context: Context) : this(context, KeystoreSnapshotCipher())

    private val appContext = context.applicationContext
    private val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

    private val owner get() = appContext.getSharedPreferences("app_identity", Context.MODE_PRIVATE)
        .getString("connector_owner", "private") ?: "private"

    private fun namespace(owner: String): String {
        return if (owner == "private") "" else "." + MessageDigest.getInstance("SHA-256")
            .digest(owner.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun snapshots(namespace: String) =
        appContext.getSharedPreferences("encrypted_snapshots$namespace", Context.MODE_PRIVATE)

    private fun key(profileId: String) = "snapshot:$profileId"
    // Legacy entries without an authenticated namespace are not accepted.
    private fun aad(namespace: String, profile: ServerProfile) =
        "last-snapshot:v2:$namespace|${profile.id}|${profile.origin}".toByteArray()

    fun save(profile: ServerProfile, snapshot: Snapshot) {
        val bounded = boundedCache(profile, snapshot)
        var encoded = runCatching { json.encodeToString(CachedEnvelope(snapshot = bounded)) }.getOrNull() ?: return
        if (encoded.length > MAX_CACHED_CHARS) {
            // The field bounds make this unreachable, but never write an unbounded payload.
            encoded = runCatching {
                json.encodeToString(CachedEnvelope(snapshot = bounded.copy(history = emptyList(), processes = bounded.processes.take(10))))
            }.getOrNull() ?: return
        }
        val namespace = namespace(owner)
        if (encoded.length > MAX_CACHED_CHARS) return
        val sealed = runCatching {
            cipher.encrypt(aad(namespace, profile), encoded.toByteArray(Charsets.UTF_8))
        }.getOrNull() ?: return // No keystore, no cache: never fall back to plaintext.
        snapshots(namespace).edit().putString(key(profile.id), Base64.encodeToString(sealed, Base64.NO_WRAP)).commit()
    }

    fun load(profile: ServerProfile): Snapshot? = loadCached(profile, owner, clearInvalid = true)?.toSnapshot()

    // Fleet reads on a background dispatcher. A rejected entry must not delete a newer write.
    internal fun loadCached(profile: ServerProfile, owner: String, clearInvalid: Boolean = false): CachedSnapshot? {
        val namespace = namespace(owner)
        val prefs = snapshots(namespace)
        val name = key(profile.id)
        val encoded = prefs.getString(name, null) ?: return null
        fun reject(): CachedSnapshot? {
            if (clearInvalid) prefs.edit().remove(name).commit()
            return null
        }
        val plaintext = runCatching {
            cipher.decrypt(aad(namespace, profile), Base64.decode(encoded, Base64.NO_WRAP))
        }.getOrElse { return reject() }
        val cached = runCatching { json.decodeFromString<CachedEnvelope>(plaintext.toString(Charsets.UTF_8)) }
            .getOrNull()?.snapshot ?: return reject()
        if (cached.profileId != profile.id || cached.origin != profile.origin || cached.capturedAt <= 0) return reject()
        return cached
    }

    fun clear(profileId: String) { snapshots(namespace(owner)).edit().remove(key(profileId)).commit() }
    fun clearAll() { snapshots(namespace(owner)).edit().clear().commit() }
}
