package io.github.mans230.rdpmonitor.ui

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import io.github.mans230.rdpmonitor.BuildConfig
import io.github.mans230.rdpmonitor.core.security.GoogleIdentity
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.security.*
import java.security.spec.MGF1ParameterSpec
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.spec.*

private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
    .callTimeout(15, TimeUnit.SECONDS).build()

private fun fingerprint(bytes: ByteArray) = io.github.mans230.rdpmonitor.core.security.phoneFingerprint(bytes)

private fun device(subject: String): KeyPair {
    val alias = "rdp.connect." + fingerprint(subject.toByteArray())
    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
    if (store.containsAlias(alias)) return KeyPair(store.getCertificate(alias).publicKey,
        store.getKey(alias, null) as PrivateKey)
    return KeyPairGenerator.getInstance("RSA", "AndroidKeyStore").run {
        initialize(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(2048).setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_OAEP)
            .setDigests(KeyProperties.DIGEST_SHA256, KeyProperties.DIGEST_SHA1).build())
        generateKeyPair()
    }
}

internal fun openReading(vm: String, packet: String, code: String, privateKey: PrivateKey, now: Long): JSONObject {
    require(packet.length <= 8192)
    val parts = packet.split('.')
    require(parts.size == 3)
    val (pub, body, signature) = parts.map { Base64.getDecoder().decode(it) }
    require(fingerprint(pub).take(24) == code && body.size >= 284)
    val signing = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(pub))
    require(Signature.getInstance("SHA256withECDSA").run {
        initVerify(signing); update(vm.toByteArray()); update(body); verify(signature)
    })
    val key = unwrapDeviceKey(privateKey, body.copyOfRange(0, 256))
    val raw = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, body, 256, 12))
        updateAAD(vm.toByteArray()); doFinal(body, 268, body.size - 268)
    }
    return JSONObject(String(raw, Charsets.UTF_8)).also { require(it.getLong("ts") in (now-45)..(now+10)) }
}

internal fun unwrapDeviceKey(privateKey: PrivateKey, wrapped: ByteArray): ByteArray =
    Cipher.getInstance("RSA/ECB/OAEPWithSHA-256AndMGF1Padding").run {
        init(Cipher.DECRYPT_MODE, privateKey, OAEPParameterSpec("SHA-256", "MGF1",
            MGF1ParameterSpec.SHA1, PSource.PSpecified.DEFAULT))
        doFinal(wrapped)
    }

private class Expired : Exception()
private class Login(val token: String, val pair: KeyPair, val email: String)

private fun discover(login: Login): List<JSONObject> {
    val pub = Base64.getEncoder().encodeToString(login.pair.public.encoded)
    val request = Request.Builder().url(BuildConfig.RELAY_ORIGIN + "/v1/discover")
        .header("Authorization", "Bearer " + login.token)
        .post(JSONObject().put("pub", pub).toString().toRequestBody("application/json".toMediaType())).build()
    return http.newCall(request).execute().use { response ->
        if (response.code == 401) throw Expired()
        check(response.isSuccessful)
        val input = response.body!!.byteStream()
        val bytes = ByteArray(1048577)
        var size = 0
        while (size < bytes.size) {
            val count = input.read(bytes, size, bytes.size - size)
            if (count < 0) break
            size += count
        }
        require(size < bytes.size)
        val rows = JSONObject(String(bytes, 0, size, Charsets.UTF_8)).getJSONArray("servers")
        List(rows.length()) { rows.getJSONObject(it) }
    }
}

@Composable
internal fun RelayEntry(enabled: Boolean) {
    val switch = io.github.mans230.rdpmonitor.LocalSwitchSource.current
    if (BuildConfig.DIRECT_PHONE) {
        WorkspaceLink("Live VM", { switch(io.github.mans230.rdpmonitor.Source.Direct) }, enabled)
    }
    if (BuildConfig.GOOGLE_MONITOR) {
        WorkspaceLink("Linked VMs", { switch(io.github.mans230.rdpmonitor.Source.Linked) }, enabled)
        return
    }
    if (BuildConfig.DIRECT_PHONE) return
    var show by remember { mutableStateOf(false) }
    WorkspaceLink("Google relay", { show = true }, enabled)
    if (show) RelayDialog { show = false }
}

@Composable
private fun RelayDialog(close: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val pins = remember { context.getSharedPreferences("relay-verification", 0) }
    var login by remember { mutableStateOf<Login?>(null) }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf("") }
    var rows by remember { mutableStateOf(listOf<JSONObject>()) }
    val session = login
    LaunchedEffect(session, lifecycle) {
        if (session == null) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (isActive) {
                try {
                    rows = withContext(Dispatchers.IO) { discover(session) }
                    status = if (rows.isEmpty()) "No VMs registered to this account." else ""
                } catch (e: CancellationException) { throw e }
                catch (_: Expired) {
                    rows = emptyList(); login = null; status = "Sign in again to refresh access."
                    break
                } catch (_: Exception) {
                    rows = emptyList(); status = "Relay unavailable. Retrying in 10 seconds."
                }
                delay(10000)
            }
        }
    }
    AlertDialog(onDismissRequest = close, title = { Text("Google relay") },
        confirmButton = { TextButton(onClick = close) { Text("Close") } },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            if (BuildConfig.RELAY_ORIGIN.isBlank()) {
                Text("This build needs a trusted relay address. Set relayOrigin when building the app.")
            } else if (session == null) {
                Text("Use the Google account registered on Windows. Only approve a phone you recognize.")
                Text(BuildConfig.RELAY_ORIGIN)
                Button(enabled = !busy, onClick = {
                    busy = true
                    scope.launch {
                        try {
                            val (profile, token) = GoogleIdentity.verifiedCredential(context, BuildConfig.GOOGLE_WEB_CLIENT_ID)
                            val keys = withContext(Dispatchers.IO) { device(profile.subject) }
                            login = Login(token, keys, profile.email)
                            status = "Finding VMs…"
                        } catch (e: CancellationException) { throw e }
                        catch (_: Exception) { status = "Sign-in did not finish. Try again." }
                        finally { busy = false }
                    }
                }) { Text("Sign in with Google") }
            } else {
                Text(session.email)
                val fp = fingerprint(session.pair.public.encoded)
                Text("Compare this phone fingerprint on Windows before approval.")
                SelectionContainer { Text(fp, style = MaterialTheme.typography.bodySmall) }
                for (row in rows) key(row.getString("vm")) {
                    val vm = row.getString("vm")
                    val pinKey = fp + vm
                    var code by remember { mutableStateOf(pins.getString(pinKey, "").orEmpty()) }
                    val packet = row.optString("packet", "")
                    HorizontalDivider()
                    Text(row.getString("name"), style = MaterialTheme.typography.titleMedium)
                    when {
                        !row.getBoolean("online") -> Text("No recent heartbeat")
                        row.isNull("packet") -> Text("Waiting for Windows approval")
                        else -> {
                            if (pins.getString(pinKey, null) == null) {
                                OutlinedTextField(code, { code = it.trim().lowercase().take(24) },
                                    label = { Text("VM verification code") }, singleLine = true)
                            }
                            if (code.length == 24) {
                                val reading by produceState<JSONObject?>(null, packet, code) {
                                    value = null
                                    val result = withContext(Dispatchers.IO) {
                                        runCatching { openReading(vm, packet, code, session.pair.private, System.currentTimeMillis()/1000) }.getOrNull()
                                    }
                                    if (result != null) {
                                        pins.edit().putString(pinKey, code).apply()
                                        value = result
                                        delay(((result.getLong("ts")+46)*1000-System.currentTimeMillis()).coerceAtLeast(0))
                                        value = null
                                    }
                                }
                                val data = reading
                                if (data == null) Text("Waiting for a fresh, verified reading. Check the VM code and time.")
                                else {
                                    Text("CPU " + data.getDouble("cpu") + "%   RAM " + data.getDouble("ram") + "%")
                                    val disks = data.getJSONObject("disks")
                                    for (disk in disks.keys()) Text(disk + "   " + disks.getDouble(disk) + "% used")
                                    Text("Uptime " + data.getLong("uptime")/60 + " min")
                                }
                            }
                        }
                    }
                }
            }
            if (status.isNotEmpty()) Text(status)
        } })
}
