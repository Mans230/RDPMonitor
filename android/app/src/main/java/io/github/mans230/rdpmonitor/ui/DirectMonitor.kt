package io.github.mans230.rdpmonitor.ui

import android.content.Context
import io.github.mans230.rdpmonitor.AppState
import io.github.mans230.rdpmonitor.VmDashboard
import io.github.mans230.rdpmonitor.core.model.*
import kotlinx.serialization.json.*
import androidx.compose.runtime.*
import kotlinx.coroutines.channels.Channel
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.security.KeyStore
import io.github.mans230.rdpmonitor.core.security.phoneFingerprint
import java.security.PrivateKey
import java.security.cert.CertificateFactory
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import javax.net.ssl.X509TrustManager

private class MissingPhoneKey : Exception()
private class AccessRemoved : Exception()

private fun approvedKey(config: JSONObject): PrivateKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val alias = store.aliases().asSequence().firstOrNull { name ->
            name.startsWith("rdp.connect.") && store.getCertificate(name)?.publicKey?.encoded?.let {
                phoneFingerprint(it)
            } == config.getString("phone")
        } ?: throw MissingPhoneKey()
        return store.getKey(alias, null) as? PrivateKey ?: throw MissingPhoneKey()
}

private fun directConfig(context: Context) =
    JSONObject(context.assets.open("direct.json").bufferedReader().use { it.readText() })

private class DirectConnection(context: Context) {
    private val config = directConfig(context)
    private val key = approvedKey(config)
    private val request: Request
    private val client: OkHttpClient

    init {
        val token = unwrapDeviceKey(key, Base64.getDecoder().decode(config.getString("wrapped")))
        val cert = CertificateFactory.getInstance("X.509").generateCertificate(
            Base64.getDecoder().decode(config.getString("cert")).inputStream())
        val trust = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setCertificateEntry("direct", cert)
        }
        val manager = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
            init(trust)
        }.trustManagers.filterIsInstance<X509TrustManager>().single()
        val tls = SSLContext.getInstance("TLS").apply { init(null, arrayOf(manager), null) }
        client = OkHttpClient.Builder().sslSocketFactory(tls.socketFactory, manager)
            .followRedirects(false).followSslRedirects(false).callTimeout(8, TimeUnit.SECONDS).build()
        request = Request.Builder().url(config.getString("url"))
            .header("Authorization", "Bearer " + token.toString(Charsets.US_ASCII)).build()
        require(request.isHttps)
    }

    fun read(): JSONObject = client.newCall(request).execute().use { response ->
        if (response.code in listOf(401, 403, 404)) throw AccessRemoved()
        check(response.isSuccessful)
        val packet = response.peekBody(8193).string()
        openReading("direct", packet, config.getString("signing"), key, System.currentTimeMillis()/1000)
    }
}

@Composable
internal fun DirectMonitor(linked: (() -> Unit)?, close: () -> Unit) {
    val context = LocalContext.current.applicationContext
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var sample by remember { mutableStateOf<JSONObject?>(null) }
    var message by remember { mutableStateOf("Connecting to Windows…") }
    val refresh = remember { Channel<Unit>(Channel.CONFLATED) }
    LaunchedEffect(lifecycle) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var connection: DirectConnection? = null
            try {
                while (isActive) {
                    var retry = true
                    try {
                        sample = withContext(Dispatchers.IO) {
                            val current = connection ?: DirectConnection(context).also { connection = it }
                            current.read()
                        }
                        message = "Connected"
                    } catch (e: CancellationException) { throw e }
                    catch (_: MissingPhoneKey) {
                        sample = null
                        message = "No Direct key on this phone. Choose a linked VM or connect a private server."
                        retry = false
                    } catch (_: AccessRemoved) {
                        sample = null
                        message = "Direct access was refused. Check approval or choose a linked VM."
                        connection = null
                        retry = false
                    } catch (_: Exception) {
                        sample = null
                        message = "No verified reading. Retrying in 10 seconds."
                    }
                    if (retry) withTimeoutOrNull(10_000) { refresh.receive() }
                    else refresh.receive()
                    if (sample == null) message = "Connecting to Windows…"
                }
            } finally { sample = null }
        }
    }
    DirectOverview(sample, message, { refresh.trySend(Unit) }, linked, close)
}

@Composable
internal fun DirectOverview(sample: JSONObject?, message: String, refresh: () -> Unit,
                            linked: (() -> Unit)?, close: () -> Unit) {
    var page by rememberSaveable { mutableIntStateOf(0) }
    var prior by remember { mutableStateOf<Snapshot?>(null) }
    val state = remember(sample) { sample?.let { runCatching { directReading(it, prior) }.getOrNull() } }
    SideEffect { prior = state?.snapshot }
    VmDashboard(state, if (sample != null && state == null) "Invalid Direct reading." else message,
        refresh, linked ?: close, page = page, select = { page = it }, name = "Windows VM",
        direct = true, privateServers = close)
}

internal fun directReading(row: JSONObject, previous: Snapshot?): AppState {
    val now = row.getLong("ts")
    val cpu = row.getDouble("cpu")
    val ram = row.getDouble("ram")
    require(cpu in 0.0..100.0 && ram in 0.0..100.0)
    val disks = row.getJSONObject("disks")
    val history = buildList {
        val delta = now - (previous?.capturedAt ?: 0L) / 1000
        if (previous != null && delta in 0..1800) {
            previous.history.forEach {
                val age = it.secondsAgo + delta.toInt()
                if (age in 1..1800) add(it.copy(secondsAgo = age))
            }
            if (delta > 30) add(ResourcePoint(1, null, null))
        }
        add(ResourcePoint(0, cpu, ram))
    }
    val snapshot = Snapshot("Windows VM", cpu, ram, null, null, null, null, null,
        disks.keys().asSequence().map { DiskRow(it, disks.getDouble(it), null) }.toList(),
        emptyList(), history, now * 1000L,
        liveHistory = history.filter { it.secondsAgo <= 60 })
    return AppState(snapshot = snapshot, connected = true, readingsAt = System.currentTimeMillis(),
        documents = mapOf("/api/sysinfo" to buildJsonObject { put("uptime_s", row.getLong("uptime")) }))
}
