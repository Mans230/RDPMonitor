package io.github.mans230.rdpmonitor

import android.content.Context
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private const val WORKSPACE_PREFS = "google-workspace-v1"
private const val MAX_RECORD = 32768
private val workspaceLock = Any()

internal fun clearGoogleWorkspace(context: Context) {
    synchronized(workspaceLock) {
        context.getSharedPreferences(WORKSPACE_PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }
}

// One slot per installation. The existing high-entropy relay session is the only account
// handle available here. Rotation discards the old layout even if logout was interrupted.
internal class GoogleWorkspaceStore(context: Context, token: String) {
    private val prefs = context.getSharedPreferences(WORKSPACE_PREFS, Context.MODE_PRIVATE)
    private val key = SecretKeySpec(MessageDigest.getInstance("SHA-256")
        .digest("workspace-v1:$token".toByteArray()), "AES")
    private val binding = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-256").digest(key.encoded))
    private val enabled = token.isNotBlank()

    fun load(): WorkspaceLayout = synchronized(workspaceLock) {
        if (!enabled) return@synchronized WorkspaceLayout()
        if (prefs.all["session"] != binding) {
            prefs.edit().clear().putString("session", binding).apply()
            return@synchronized WorkspaceLayout()
        }
        val record = prefs.all["layout"] as? String ?: return@synchronized WorkspaceLayout()
        runCatching {
            require(record.length <= MAX_RECORD)
            val bytes = Base64.getDecoder().decode(record)
            require(bytes.size > 28)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes, 0, 12))
            val plain = cipher.doFinal(bytes, 12, bytes.size - 12)
            Json.decodeFromString<WorkspaceLayout>(plain.decodeToString()).normalized()
        }.getOrElse {
            prefs.edit().remove("layout").apply()
            WorkspaceLayout()
        }
    }

    fun save(layout: WorkspaceLayout): Boolean = synchronized(workspaceLock) {
        // A callback from a dismissed editor must never restore data after sign-out.
        if (!enabled || prefs.all["session"] != binding) return@synchronized false
        runCatching {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key)
            require(cipher.iv.size == 12)
            val plain = Json.encodeToString(layout.normalized()).encodeToByteArray()
            val record = Base64.getEncoder().encodeToString(cipher.iv + cipher.doFinal(plain))
            require(record.length <= MAX_RECORD)
            prefs.edit().putString("layout", record).apply()
            true
        }.getOrDefault(false)
    }
}
