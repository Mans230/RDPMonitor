package io.github.mans230.rdpmonitor.core.storage

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.mans230.rdpmonitor.alerting.PhoneAlerts
import io.github.mans230.rdpmonitor.clearGoogleOffline
import io.github.mans230.rdpmonitor.clearGooglePush
import io.github.mans230.rdpmonitor.clearGoogleWorkspace
import io.github.mans230.rdpmonitor.core.model.AppSession
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.security.PendingPairing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

class DeviceStore(context: Context) {
    private val appContext = context.applicationContext
    private val identity = appContext.getSharedPreferences("app_identity", Context.MODE_PRIVATE)
    fun accountOwner(): String? {
        val owner = identity.getString("connector_owner", null)?.takeIf { it.isNotBlank() } ?: return null
        return owner.takeIf {
            identity.getString("subject", null) == owner ||
                (identity.getString("subject", null) == null && identity.getString("local_owner", null) == owner)
        }
    }

    internal fun useLocalOwner(): Boolean {
        val owner = identity.getString("local_owner", null) ?: "local:${UUID.randomUUID()}"
        return identity.edit().putString("local_owner", owner).putString("connector_owner", owner)
            .remove("subject").remove("email").remove("name").commit()
    }
    private val namespace: String get() {
        val owner = identity.getString("connector_owner", null)
        // Keep the legacy private workspace; Google subjects retain their existing namespaces.
        return if (owner == null || owner == "private" || owner == identity.getString("local_owner", null)) ""
        else "." + io.github.mans230.rdpmonitor.core.security.phoneFingerprint(owner.toByteArray())
    }
    private val profiles get() = appContext.getSharedPreferences("server_profiles$namespace", Context.MODE_PRIVATE)
    private val secrets get() = appContext.getSharedPreferences("encrypted_sessions$namespace", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val alias = "rdpmonitor.device-session.v1"
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build())
        }.generateKey()
    }
    private fun put(name: String, value: String?, aad: String = name) {
        if (value == null) { secrets.edit().remove(name).commit(); return }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()); updateAAD(aad.toByteArray()) }
        val bytes = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        secrets.edit().putString(name, Base64.encodeToString(bytes, Base64.NO_WRAP)).commit()
    }
    private fun get(name: String, aad: String = name): String? = runCatching {
        val encoded = secrets.getString(name, null) ?: return null
        val data = Base64.decode(encoded, Base64.NO_WRAP)
        require(data.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOfRange(0, 12)))
            updateAAD(aad.toByteArray())
        }
        cipher.doFinal(data.copyOfRange(12, data.size)).toString(Charsets.UTF_8)
    }.getOrElse { secrets.edit().remove(name).commit(); null }

    fun profiles(): List<ServerProfile> = runCatching {
        json.decodeFromString<List<ServerProfile>>(profiles.getString("servers", "[]")!!)
    }.getOrDefault(emptyList())
    fun save(profile: ServerProfile) {
        val list = profiles().filterNot { it.id == profile.id || it.origin == profile.origin } + profile
        profiles.edit().putString("servers", json.encodeToString(list)).commit()
    }
    fun remove(id: String) {
        profiles.edit().putString("servers", json.encodeToString(profiles().filterNot { it.id == id })).commit()
        clearSession(id)
    }
    fun session(id: String): AppSession? = get("session:$id")?.let { runCatching { json.decodeFromString<AppSession>(it) }.getOrNull() }
    fun session(value: AppSession) = put("session:${value.profileId}", json.encodeToString(value))
    fun clearSession(id: String) {
        PhoneAlerts.sessionEnding(appContext, id)
        put("session:$id", null)
    }
    fun clearSessions() {
        PhoneAlerts.sessionEnding(appContext, null)
        synchronized(googleDataLock) {
            clearGoogleData()
            secrets.edit().clear().commit()
            sessionChanges.value++
        }
    }
    internal fun hasPendingRequest() = secrets.contains("pending") && pending()?.let {
        System.currentTimeMillis() - it.createdAt in 0..600_000L
    } == true
    fun pending(): PendingPairing? = get("pending")?.let { runCatching { json.decodeFromString<PendingPairing>(it) }.getOrNull() }
    fun pending(value: PendingPairing?) = put("pending", value?.let { json.encodeToString(it) })
    fun pendingUrl(): String? = get("pending-url")
    fun pendingUrl(value: String?) = put("pending-url", value)
    private fun clearGoogleData() {
        put("current-server", null)
        clearGoogleOffline(appContext)
        clearGoogleWorkspace(appContext)
        clearGooglePush(appContext) // Includes local notification history.
    }

    internal fun googleAccess(): String? = synchronized(googleDataLock) {
        if (!secrets.contains(ACCESS)) return@synchronized null
        val token = get(ACCESS)?.takeIf { it.isNotBlank() }
        if (token == null) saveGoogleAccess(null)
        token
    }

    internal fun saveGoogleAccess(value: String?) = synchronized(googleDataLock) {
        require(value == null || value.isNotBlank())
        clearGoogleData()
        put(ACCESS, value)
        sessionChanges.value = sessionChanges.value + 1
    }

    // An expired request from another activity must not sign out a newer account.
    internal fun endGoogleSession(expected: String): Boolean = synchronized(googleDataLock) {
        val current = googleAccess()
        if (current != expected) return@synchronized false
        saveGoogleAccess(null)
        true
    }

    internal fun currentServer(token: String) = get("current-server", "current-server:$token")
    internal fun rememberServer(token: String, id: String) = synchronized(googleDataLock) {
        if (googleAccess() == token) put("current-server", id, "current-server:$token")
    }

    internal fun googleSnapshot(token: String) = get(SNAPSHOT, "$SNAPSHOT:$token")
    internal fun saveGoogleSnapshot(token: String, value: String) = put(SNAPSHOT, value, "$SNAPSHOT:$token")
    internal fun clearGoogleSnapshot() = put(SNAPSHOT, null)

    internal companion object {
        val googleDataLock = Any()
        private val sessionChanges = MutableStateFlow(0L)
        val googleSessionChanges = sessionChanges.asStateFlow()
        private const val ACCESS = "google-monitor-v1"
        private const val SNAPSHOT = "google-offline-v1"
    }
}
