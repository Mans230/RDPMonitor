package io.github.mans230.rdpmonitor.core.storage

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import io.github.mans230.rdpmonitor.alerting.PhoneAlerts
import io.github.mans230.rdpmonitor.core.model.AppSession
import io.github.mans230.rdpmonitor.core.model.ServerProfile
import io.github.mans230.rdpmonitor.core.security.PendingPairing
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
    private fun namespace(owner: String?): String {
        // Keep the legacy private workspace; Google subjects retain their existing namespaces.
        return if (owner == null || owner == "private" || owner == identity.getString("local_owner", null)) ""
        else "." + java.security.MessageDigest.getInstance("SHA-256").digest(owner.toByteArray()).joinToString("") { "%02x".format(it) }
    }
    private val owner get() = identity.getString("connector_owner", null)
    private val profiles get() = profilePrefs(owner)
    private val secrets get() = sessionPrefs(owner)
    private fun profilePrefs(owner: String?) = appContext.getSharedPreferences("server_profiles${namespace(owner)}", Context.MODE_PRIVATE)
    private fun sessionPrefs(owner: String?) = appContext.getSharedPreferences("encrypted_sessions${namespace(owner)}", Context.MODE_PRIVATE)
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
    private fun put(name: String, value: String?) {
        if (value == null) { secrets.edit().remove(name).commit(); return }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, key()); updateAAD(name.toByteArray()) }
        val bytes = cipher.iv + cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        secrets.edit().putString(name, Base64.encodeToString(bytes, Base64.NO_WRAP)).commit()
    }
    private fun get(name: String, prefs: SharedPreferences = secrets, clearInvalid: Boolean = true): String? = runCatching {
        val encoded = prefs.getString(name, null) ?: return null
        val data = Base64.decode(encoded, Base64.NO_WRAP)
        require(data.size > 28)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, data.copyOfRange(0, 12)))
            updateAAD(name.toByteArray())
        }
        cipher.doFinal(data.copyOfRange(12, data.size)).toString(Charsets.UTF_8)
    }.getOrElse { if (clearInvalid) prefs.edit().remove(name).commit(); null }

    fun profiles(): List<ServerProfile> = profiles(profiles)
    internal fun profiles(owner: String): List<ServerProfile> = profiles(profilePrefs(owner))
    private fun profiles(prefs: SharedPreferences): List<ServerProfile> = runCatching {
        json.decodeFromString<List<ServerProfile>>(prefs.getString("servers", "[]")!!)
    }.getOrDefault(emptyList())
    fun save(profile: ServerProfile) {
        val list = profiles().filterNot { it.id == profile.id || it.origin == profile.origin } + profile
        profiles.edit().putString("servers", json.encodeToString(list)).commit()
    }
    fun remove(id: String) {
        profiles.edit().putString("servers", json.encodeToString(profiles().filterNot { it.id == id })).commit()
        clearSession(id)
    }
    fun session(id: String): AppSession? = decodeSession(get("session:$id"))
    internal fun session(id: String, owner: String): AppSession? =
        decodeSession(get("session:$id", sessionPrefs(owner), clearInvalid = false))
    private fun decodeSession(value: String?): AppSession? =
        value?.let { runCatching { json.decodeFromString<AppSession>(it) }.getOrNull() }
    fun session(value: AppSession) = put("session:${value.profileId}", json.encodeToString(value))
    fun clearSession(id: String) {
        PhoneAlerts.sessionEnding(appContext, id)
        put("session:$id", null)
    }
    fun clearSessions() {
        PhoneAlerts.sessionEnding(appContext, null)
        secrets.edit().clear().commit()
    }
    fun pending(): PendingPairing? = get("pending")?.let { runCatching { json.decodeFromString<PendingPairing>(it) }.getOrNull() }
    fun pending(value: PendingPairing?) = put("pending", value?.let { json.encodeToString(it) })
    fun pendingUrl(): String? = get("pending-url")
    fun pendingUrl(value: String?) = put("pending-url", value)
}
