package io.github.mans230.rdpmonitor.core.network

import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.core.security.*
import io.github.mans230.rdpmonitor.data.SnapshotDecoder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class ServerHealth(val pairingAvailable: Boolean, val pairingDisabled: Boolean = false) {
    internal val pairingMessage: String get() = if (pairingDisabled) "Enable mobile pairing on the server"
        else "Update the server suite to enable app pairing."
}
data class PairingLaunch(val pending: PendingPairing, val url: String)

/** Why a 1 Hz probe failed. The kind is evidence, not a guess at the server's internal state. */
enum class NetworkProbeFailureKind { Timeout, Dns, Connect, Tls, AuthExpired, ServerError, Busy, Unknown }
data class NetworkProbeFailure(val kind: NetworkProbeFailureKind, val httpStatus: Int?, val evidence: String)
sealed interface NetworkProbeResult {
    data class Ready(val sample: NetworkProbeSample) : NetworkProbeResult
    data class Failed(val failure: NetworkProbeFailure) : NetworkProbeResult
    /** Older panels do not have /api/network; keep using the network block in /api/stats. */
    data object Unsupported : NetworkProbeResult
}
internal class ShortCodePairing(
    val pending: PendingPairing,
    val requestId: String,
    val confirmationCode: String,
    val expiresIn: Int,
)

class PanelApi(private val client: OkHttpClient = OkHttpClient.Builder()
    .followRedirects(false).followSslRedirects(false).readTimeout(330, TimeUnit.SECONDS).callTimeout(15, TimeUnit.SECONDS).build()) {
    private data class Reply(val status: Int, val body: String, val cookies: List<String>)
    private fun builder(origin: String, path: String, session: AppSession?, mutation: Boolean = false): Request.Builder {
        val canonical = PrivateOrigin.parse(origin)
        require(path.startsWith("/api/") || path == "/health")
        // The cached expiry is only local idle bookkeeping. Let the server decide whether the cookie
        // is still valid so a successful request can slide the deadline instead of forcing a sign-in.
        if (session != null) require(session.origin == canonical) { "Sign in again." }
        val builder = Request.Builder().url(canonical + path).header("Accept", "application/json")
            .header("User-Agent", "RDPMonitor-Android/0.1")
        session?.let { builder.header("Cookie", it.cookie) }
        if (mutation) {
            builder.header("Origin", canonical)
            session?.let { builder.header("X-CSRF-Token", it.csrf) }
        }
        return builder
    }

    private fun request(origin: String, path: String, body: JsonObject? = null, session: AppSession? = null): Reply {
        val request = builder(origin, path, session, mutation = body != null)
        body?.let { request.post(it.toString().toRequestBody("application/json".toMediaType())) }
        val call = client.newCall(request.build())
        if (path == "/api/action") {
            call.timeout().timeout(330, TimeUnit.SECONDS)
        } else if (path.startsWith("/api/network")) {
            call.timeout().timeout(4, TimeUnit.SECONDS)
        } else if (path.startsWith("/api/diag") || path == "/api/setup") {
            call.timeout().timeout(180, TimeUnit.SECONDS)
        }
        return call.execute().use(::readReply)
    }

    private fun readReply(response: Response): Reply {
        val output = ByteArrayOutputStream()
        response.body?.byteStream()?.use { stream ->
            val buffer = ByteArray(4096)
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                require(output.size() + count <= 2 * 1024 * 1024) { "Server response is too large." }
                output.write(buffer, 0, count)
            }
        }
        return Reply(response.code, output.toString("UTF-8"), response.headers.values("Set-Cookie"))
    }

    private suspend fun shortCodeRequest(origin: String, path: String, body: JsonObject): Reply =
        suspendCancellableCoroutine { continuation ->
            val request = builder(origin, path, session = null, mutation = true)
                .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

                override fun onResponse(call: Call, response: Response) {
                    val reply = try {
                        response.use(::readReply)
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                        return
                    }
                    continuation.resume(reply)
                }
            })
        }

    /** A GET whose OkHttp call is cancelled with its coroutine, so a superseded search stops. */
    private suspend fun requestAsync(origin: String, path: String, session: AppSession): Reply =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(builder(origin, path, session).build())
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

                override fun onResponse(call: Call, response: Response) {
                    val reply = try {
                        response.use(::readReply)
                    } catch (error: Exception) {
                        continuation.resumeWithException(error)
                        return
                    }
                    continuation.resume(reply)
                }
            })
        }

    private suspend fun <T> safe(block: suspend () -> DataResult<T>): DataResult<T> = withContext(Dispatchers.IO) {
        try { block() } catch (e: Exception) {
            when (e) {
                is kotlinx.coroutines.CancellationException -> throw e
                is java.net.UnknownHostException, is java.net.ConnectException, is java.net.SocketTimeoutException ->
                    DataResult.Failed("Cannot reach this server. Check your private network and the server address.")
                is javax.net.ssl.SSLException -> DataResult.Failed("Private HTTPS failed. Run bridge-check on Windows to verify the HTTPS route and certificate.")
                else -> DataResult.Failed("The server request could not be completed. Check the connection and retry.")
            }
        }
    }
    suspend fun health(profile: ServerProfile): DataResult<ServerHealth> = safe {
        val reply = request(profile.origin, "/health")
        val json = runCatching { Json.parseToJsonElement(reply.body).jsonObject }.getOrNull()
        if (reply.status != 200 || json?.get("ok")?.jsonPrimitive?.booleanOrNull != true || json["auth"]?.jsonPrimitive?.content != "passkey")
            DataResult.Failed("This address did not return a healthy Passkey-enabled RDPMonitor panel.")
        else {
            fun flag(name: String) = (json[name] as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
            val available = flag("mobile_pairing") == true
            val disabled = flag("mobile_pairing") == false &&
                (flag("mobile_pairing_supported") == true || flag("mobile_code_pairing") == false)
            DataResult.Ready(ServerHealth(available, disabled))
        }
    }
    /** Opt-in server bridge. Older servers return PairingUnavailable, never fake success. */
    suspend fun beginPairing(profile: ServerProfile, scope: String): DataResult<PairingLaunch> = safe {
        require(scope in setOf("monitoring:read", "administration"))
        val pending = BrowserPairing.create(profile.id, profile.origin, System.currentTimeMillis()).copy(scope = scope)
        val reply = request(profile.origin, "/api/mobile/v1/pairings", buildJsonObject {
            put("code_challenge", BrowserPairing.challenge(pending.verifier)); put("code_challenge_method", "S256")
            put("state", pending.state); put("redirect_uri", BrowserPairing.REDIRECT)
            put("scope", pending.scope)
        })
        if (reply.status == 404 || reply.status == 501) DataResult.PairingUnavailable
        else if (reply.status == 200 || reply.status == 201) {
            val data = Json.parseToJsonElement(reply.body).jsonObject
            val url = data.getValue("authorization_url").jsonPrimitive.content
            require(data["confirmation_code"]?.jsonPrimitive?.content == BrowserPairing.matchCode(BrowserPairing.challenge(pending.verifier)))
            DataResult.Ready(PairingLaunch(pending, PrivateOrigin.sameServerUrl(profile.origin, url)))
        } else DataResult.Failed("The server could not start app sign-in. Retry later.")
    }

    internal suspend fun beginShortCodePairing(profile: ServerProfile): DataResult<ShortCodePairing> = safe {
        val pending = BrowserPairing.create(profile.id, profile.origin, System.currentTimeMillis())
        val reply = shortCodeRequest(profile.origin, "/api/mobile/v1/code/start", buildJsonObject {
            put("code_challenge", BrowserPairing.challenge(pending.verifier))
            put("code_challenge_method", "S256")
            put("redirect_uri", BrowserPairing.REDIRECT)
        })
        when (reply.status) {
            201 -> {
                val data = Json.parseToJsonElement(reply.body).jsonObject
                val requestId = data.getValue("request").jsonPrimitive
                val code = data.getValue("confirmation_code").jsonPrimitive
                val expiry = data.getValue("expires_in").jsonPrimitive
                require(requestId.isString && requestId.content.matches(Regex("[A-Za-z0-9_-]{32,}")))
                require(code.isString && code.content.matches(Regex("[0-9A-F]{4}-[0-9A-F]{4}")))
                val seconds = expiry.intOrNull
                require(!expiry.isString && seconds != null && seconds in 1..300)
                DataResult.Ready(ShortCodePairing(pending, requestId.content, code.content, seconds))
            }
            404, 405, 501 -> DataResult.PairingUnavailable
            429 -> DataResult.Failed("Too many pairing attempts. Wait a minute and try again.")
            else -> DataResult.Failed("The server could not start code pairing. Try again or use browser approval.")
        }
    }

    internal suspend fun shortCodeStatus(pairing: ShortCodePairing): DataResult<PairingCallback?> = safe {
        val body = buildJsonObject {
            put("request", pairing.requestId)
            put("code_verifier", pairing.pending.verifier)
        }
        val path = "/api/mobile/v1/code/status"
        val reply = try {
            shortCodeRequest(pairing.pending.origin, path, body)
        } catch (error: java.io.IOException) {
            if (error is javax.net.ssl.SSLException) throw error
            delay(300)
            shortCodeRequest(pairing.pending.origin, path, body)
        }
        when (reply.status) {
            200 -> {
                val data = Json.parseToJsonElement(reply.body).jsonObject
                when (data.getValue("status").jsonPrimitive.content) {
                    "pending" -> DataResult.Ready(null)
                    "approved" -> {
                        val code = data.getValue("code").jsonPrimitive
                        require(code.isString && code.content.matches(Regex("[A-Za-z0-9_-]{43}")))
                        DataResult.Ready(PairingCallback(code.content, pairing.pending))
                    }
                    else -> DataResult.Failed("The code pairing response was invalid. Start again.")
                }
            }
            403, 404, 410 -> DataResult.Failed("This pairing code expired or could not be verified. Connect again for a new code.")
            429 -> DataResult.Failed("Too many pairing attempts. Wait a minute and try again.")
            else -> DataResult.Failed("The server could not check code pairing. Start again.")
        }
    }

    internal suspend fun claimInvitation(profile: ServerProfile, invite: PhoneInvitation): DataResult<AppSession> {
        require(profile.origin == invite.origin)
        val pending = BrowserPairing.create(profile.id, profile.origin, System.currentTimeMillis())
        val result = safe<PairingCallback> {
            val reply = request(profile.origin, "/api/mobile/v1/invitations/claim", buildJsonObject {
                put("invitation", invite.token)
                put("code_challenge", BrowserPairing.challenge(pending.verifier))
                put("code_challenge_method", "S256")
                put("redirect_uri", BrowserPairing.REDIRECT)
            })
            when (reply.status) {
                201 -> {
                    val code = Json.parseToJsonElement(reply.body).jsonObject["code"]?.jsonPrimitive?.content
                    require(code != null && code.matches(Regex("[A-Za-z0-9_-]{43}")))
                    DataResult.Ready(PairingCallback(code, pending))
                }
                404, 501 -> DataResult.PairingUnavailable
                429 -> DataResult.Failed("The server is limiting pairing attempts. Wait a minute and reopen a fresh link.")
                else -> DataResult.Failed("The pairing link was rejected or expired. Create a fresh link on Windows.")
            }
        }
        return when (result) {
            is DataResult.Ready -> exchange(result.value)
            is DataResult.Failed -> result
            DataResult.PairingUnavailable -> DataResult.PairingUnavailable
            DataResult.SignInRequired -> DataResult.SignInRequired
        }
    }

    suspend fun exchange(callback: PairingCallback): DataResult<AppSession> = safe {
        val pending = callback.pending
        val reply = request(pending.origin, "/api/mobile/v1/exchange", buildJsonObject {
            put("code", callback.code); put("code_verifier", pending.verifier); put("redirect_uri", BrowserPairing.REDIRECT)
        })
        if (reply.status != 200) DataResult.Failed("App sign-in was rejected or expired. Start again.")
        else {
            val data = Json.parseToJsonElement(reply.body).jsonObject
            require(data["scope"]?.jsonPrimitive?.content == pending.scope) { "Approved session permissions did not match" }
            val cookie = reply.cookies.firstOrNull {
                it.startsWith("rdpwc_session=") && it.contains("; Secure", true) && it.contains("; HttpOnly", true)
            }?.substringBefore(';') ?: error("Secure session cookie missing")
            val seconds = data["idle_timeout_seconds"]?.jsonPrimitive?.intOrNull?.coerceIn(60, 1800) ?: 1800
            val csrf = data["csrf"]?.jsonPrimitive?.content?.takeIf { it.length in 16..256 } ?: error("CSRF missing")
            DataResult.Ready(AppSession(pending.profileId, pending.origin, cookie, csrf,
                data["actor"]?.jsonPrimitive?.content ?: "Signed in", System.currentTimeMillis() + seconds * 1000L, seconds, pending.scope))
        }
    }
    suspend fun snapshot(profile: ServerProfile, session: AppSession): DataResult<Snapshot> = safe {
        val reply = request(profile.origin, "/api/stats", session = session)
        when (reply.status) {
            401, 403 -> DataResult.SignInRequired
            200 -> DataResult.Ready(SnapshotDecoder.decode(reply.body))
            else -> DataResult.Failed("Monitoring could not be refreshed. Previous readings have been retained.")
        }
    }

    /**
     * One inexpensive 1 Hz network read. Failures keep their transport evidence so the app can name a cause instead of
     * guessing one; a missing endpoint is [NetworkProbeResult.Unsupported], not an outage.
     */
    suspend fun networkProbe(profile: ServerProfile, session: AppSession, sinceMillis: Long = 0L): NetworkProbeResult = withContext(Dispatchers.IO) {
        try {
            val path = if (sinceMillis > 0)
                "/api/network?since=" + String.format(java.util.Locale.US, "%.3f", sinceMillis / 1_000.0)
            else "/api/network"
            val reply = request(profile.origin, path, session = session)
            when {
                reply.status == 200 -> NetworkProbeResult.Ready(SnapshotDecoder.networkProbe(reply.body))
                reply.status in setOf(403, 404, 501) -> NetworkProbeResult.Unsupported
                reply.status == 401 ->
                    NetworkProbeResult.Failed(NetworkProbeFailure(NetworkProbeFailureKind.AuthExpired, reply.status,
                        "HTTP ${reply.status} sign-in expired"))
                reply.status == 429 || reply.status in setOf(502, 503, 504) ->
                    NetworkProbeResult.Failed(NetworkProbeFailure(NetworkProbeFailureKind.Busy, reply.status,
                        "HTTP ${reply.status} panel or relay unavailable"))
                reply.status in 500..599 ->
                    NetworkProbeResult.Failed(NetworkProbeFailure(NetworkProbeFailureKind.ServerError, reply.status,
                        "HTTP ${reply.status} server error"))
                else ->
                    NetworkProbeResult.Failed(NetworkProbeFailure(NetworkProbeFailureKind.Unknown, reply.status,
                        "HTTP ${reply.status}"))
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: java.net.SocketTimeoutException) {
            NetworkProbeResult.Failed(NetworkProbeFailure(NetworkProbeFailureKind.Timeout, null, "Request timed out"))
        } catch (_: java.net.UnknownHostException) {
            NetworkProbeResult.Failed(NetworkProbeFailure(NetworkProbeFailureKind.Dns, null, "DNS lookup failed"))
        } catch (error: java.net.ConnectException) {
            val detail = error.message?.takeIf { it.isNotBlank() }?.let { "Connection failed: $it" } ?: "Connection failed"
            NetworkProbeResult.Failed(NetworkProbeFailure(NetworkProbeFailureKind.Connect, null, detail))
        } catch (_: javax.net.ssl.SSLException) {
            NetworkProbeResult.Failed(NetworkProbeFailure(NetworkProbeFailureKind.Tls, null, "TLS handshake failed"))
        } catch (error: IOException) {
            NetworkProbeResult.Failed(NetworkProbeFailure(NetworkProbeFailureKind.Unknown, null,
                error.message?.takeIf { it.isNotBlank() } ?: "Network request failed"))
        } catch (_: Exception) {
            NetworkProbeResult.Failed(NetworkProbeFailure(NetworkProbeFailureKind.Unknown, null, "Network request failed"))
        }
    }

    suspend fun resourceHistory(profile: ServerProfile, session: AppSession, sample: Snapshot): DataResult<List<ResourcePoint>> = safe {
        val reply = request(profile.origin, "/api/history", session = session)
        when (reply.status) {
            401 -> DataResult.SignInRequired
            200 -> DataResult.Ready(SnapshotDecoder.withHistory(sample, reply.body).history)
            else -> DataResult.Failed("Resource history is unavailable.")
        }
    }

    /** Bounded server search: processes beyond the sample, transfer filenames and activity. */
    suspend fun search(profile: ServerProfile, session: AppSession, query: String): DataResult<ServerSearchPayload> = safe {
        require(query.trim().length in 2..64) { "search term" }
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val reply = requestAsync(profile.origin, "/api/search?q=$encoded", session)
        when (reply.status) {
            200 -> DataResult.Ready(parseServerSearch(Json.parseToJsonElement(reply.body).jsonObject))
            400 -> DataResult.Failed(runCatching {
                Json.parseToJsonElement(reply.body).jsonObject["error"]?.jsonPrimitive?.content
            }.getOrNull() ?: "Enter a longer search term.")
            401 -> DataResult.SignInRequired
            403 -> DataResult.Failed("Server search unavailable. Showing local matches.")
            404, 501 -> DataResult.PairingUnavailable
            else -> DataResult.Failed("Search is unavailable on this server (${reply.status}).")
        }
    }

    suspend fun appHistory(profile: ServerProfile, session: AppSession, name: String): DataResult<List<AppHistoryPoint>> = safe {
        val query = java.net.URLEncoder.encode(name, "UTF-8")
        val reply = request(profile.origin, "/api/apps/history?app=$query", session = session)
        when (reply.status) {
            200 -> DataResult.Ready(SnapshotDecoder.appHistory(reply.body))
            401 -> DataResult.SignInRequired
            403, 404, 501 -> DataResult.PairingUnavailable
            else -> DataResult.Failed("Application history could not be loaded. Try again.")
        }
    }
    suspend fun appIcon(profile: ServerProfile, session: AppSession, name: String): DataResult<String?> = safe {
        val query = java.net.URLEncoder.encode(name, "UTF-8")
        val reply = request(profile.origin, "/api/apps/icon?app=$query", session = session)
        when (reply.status) {
            200 -> DataResult.Ready((Json.parseToJsonElement(reply.body).jsonObject["icon"] as? JsonPrimitive)
                ?.contentOrNull?.takeIf { it.length in 4..21_848 })
            403, 404, 501 -> DataResult.PairingUnavailable
            401 -> DataResult.SignInRequired
            else -> DataResult.Failed("The application icon is unavailable.")
        }
    }

    internal inner class FilesConnection(
        private val profile: ServerProfile,
        private val session: () -> AppSession?,
    ) {
        private fun url(path: String, vararg query: Pair<String, String>) = "/api/files/v1/$path" +
            query.joinToString("&", prefix = if (query.isEmpty()) "" else "?") { (key, value) ->
                "$key=${URLEncoder.encode(value, "UTF-8")}"
            }

        /** A denied monitoring grant is told what it is missing instead of receiving a bare refusal. */
        private fun transferError(status: Int) = when (status) {
            in 300..399 -> DataResult.SignInRequired
            401 -> DataResult.SignInRequired
            403 -> DataResult.Failed(if (session()?.scope == "monitoring:read")
                "The Windows owner can allow monitoring downloads. Uploads require administration."
                else "Windows denied access. Check its file-transfer permissions.", accessDenied = true)
            404, 501 -> DataResult.PairingUnavailable
            503 -> DataResult.Failed("The file service is temporarily unavailable.")
            409 -> DataResult.Failed("The file or transfer changed. Refresh its status and try again.")
            412, 416 -> DataResult.Failed("The server file changed. Refresh the folder and start a fresh download.")
            413 -> DataResult.Failed("The file exceeds the server's transfer limit.")
            else -> DataResult.Failed("The file transfer could not be completed. Try again.")
        }

        private suspend fun <T> json(path: String, body: JsonObject? = null, parse: (JsonObject) -> T): DataResult<T> = safe {
            val active = session() ?: return@safe DataResult.SignInRequired
            val reply = request(profile.origin, path, body, active)
            if (reply.status !in 200..201) return@safe transferError(reply.status)
            // A success this client cannot read means the address is not serving the transfer API at all.
            val data = runCatching { Json.parseToJsonElement(reply.body).jsonObject }.getOrNull()
                ?: return@safe DataResult.PairingUnavailable
            try {
                DataResult.Ready(parse(data))
            } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                DataResult.PairingUnavailable
            }
        }

        suspend fun limits(): DataResult<TransferLimits> = json(url("roots")) { data ->
            val roots = data.getValue("roots").jsonArray.map { element ->
                val row = element.jsonObject
                TransferRoot(row.getValue("id").jsonPrimitive.content, row.getValue("name").jsonPrimitive.content,
                    row.getValue("can_upload").jsonPrimitive.boolean)
            }
            val max = data.getValue("max_bytes").jsonPrimitive.long.coerceAtMost(512L * 1024 * 1024)
            val chunk = data.getValue("chunk_bytes").jsonPrimitive.int
            require(max > 0 && chunk in 1..1_048_576)
            TransferLimits(roots, max, chunk)
        }

        suspend fun folder(root: String, path: String, cursor: String?): DataResult<TransferPage> {
            val endpoint = if (cursor == null) url("list", "root" to root, "path" to path)
                else url("list", "root" to root, "path" to path, "cursor" to cursor)
            return json(endpoint) { data ->
                val entries = data.getValue("entries").jsonArray.mapNotNull { element ->
                    val row = element.jsonObject
                    val name = row.getValue("name").jsonPrimitive.content
                    val entryPath = row.getValue("path").jsonPrimitive.content
                    val kind = row.getValue("kind").jsonPrimitive.content
                    if (name.isBlank() || entryPath != (if (path.isEmpty()) name else "$path/$name")) return@mapNotNull null
                    if (kind !in setOf("file", "folder")) return@mapNotNull null
                    TransferEntry(name, entryPath, kind == "folder", row["size"]?.jsonPrimitive?.longOrNull,
                        row["etag"]?.jsonPrimitive?.contentOrNull)
                }
                TransferPage(entries, data["next_cursor"]?.jsonPrimitive?.contentOrNull)
            }
        }

        suspend fun startUpload(root: String, path: String, name: String, size: Long): DataResult<StartedUpload> =
            json(url("uploads"), buildJsonObject {
                put("root", root); put("path", path); put("name", name); put("size", size)
            }) { StartedUpload(it.getValue("id").jsonPrimitive.content.also(::validateUploadId), uploadProgress(it)) }

        suspend fun uploadStatus(id: String): DataResult<RemoteUpload> {
            validateUploadId(id)
            return json(url("uploads/$id"), parse = ::uploadProgress)
        }

        suspend fun uploadChunk(id: String, offset: Long, data: ByteArray, length: Int): DataResult<RemoteUpload> = safe {
            validateUploadId(id)
            require(offset >= 0 && length in 1..minOf(data.size, 1_048_576))
            val active = session() ?: return@safe DataResult.SignInRequired
            val request = builder(profile.origin, url("uploads/$id"), active, mutation = true)
                .header("X-RDP-Offset", offset.toString())
                .put(data.toRequestBody("application/octet-stream".toMediaType(), 0, length))
            client.newCall(request.build()).execute().use { response ->
                if (!response.isSuccessful) transferError(response.code)
                else {
                    val bytes = response.body?.byteStream()?.readNBytesCompat(4_097) ?: error("No transfer receipt.")
                    require(bytes.size <= 4096)
                    DataResult.Ready(uploadProgress(Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject))
                }
            }
        }

        suspend fun download(root: String, entry: TransferEntry, partial: File, knownTag: String? = entry.etag,
            acceptTag: (String) -> Unit = {}, progress: (Long) -> Unit): DataResult<Unit> {
            val context = currentCoroutineContext()
            val tagPattern = Regex("""["][-A-Za-z0-9._:]{1,128}["]""")
            return safe {
                val expected = entry.size ?: error("No file size.")
                val tag = knownTag?.also { require(it.matches(tagPattern)) }
                val offset = partial.length()
                if (offset !in 0..expected || (offset > 0 && tag == null))
                    return@safe DataResult.Failed("This partial download cannot be resumed. Refresh the folder and start a fresh download.")
                val active = session() ?: return@safe DataResult.SignInRequired
                if (offset > 0 && offset == expected) return@safe DataResult.Ready(Unit)
                val request = builder(profile.origin, url("download", "root" to root, "path" to entry.path), active)
                    .header("Accept", "application/octet-stream").header("Accept-Encoding", "identity")
                tag?.let { request.header("If-Match", it) }
                if (offset > 0) request.header("Range", "bytes=$offset-")
                val call = client.newCall(request.build())
                call.timeout().timeout(5, TimeUnit.MINUTES)
                call.execute().use { response ->
                    if (response.code != (if (offset == 0L) 200 else 206)) return@safe transferError(response.code)
                    val receivedTag = response.header("ETag")?.takeIf { it.matches(tagPattern) }
                    val declaredBytes = response.header("Content-Length")?.toLongOrNull()
                    if (receivedTag == null || (tag != null && receivedTag != tag) ||
                        (declaredBytes != null && declaredBytes != expected - offset) ||
                        (offset > 0 && response.header("Content-Range") != "bytes $offset-${expected - 1}/$expected"))
                        return@safe DataResult.Failed("The server file changed. Refresh the folder and start a fresh download.")
                    acceptTag(receivedTag)
                    val stream = response.body?.byteStream() ?: error("Empty response.")
                    FileOutputStream(partial, offset > 0).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        var received = offset
                        var lastReported = offset
                        while (received < expected) {
                            context.ensureActive()
                            val count = stream.read(buffer, 0, minOf(buffer.size.toLong(), expected - received).toInt())
                            if (count < 0) return@safe DataResult.Failed("The download was interrupted. Retry to resume it.")
                            output.write(buffer, 0, count)
                            received += count
                            if (received == expected || received - lastReported >= 256 * 1024) {
                                lastReported = received
                                progress(received)
                            }
                        }
                    }
                    DataResult.Ready(Unit)
                }
            }
        }

        private fun validateUploadId(id: String) { require(id.matches(Regex("[A-Za-z0-9_-]{16,128}"))) }
        private fun uploadProgress(data: JsonObject) = RemoteUpload(
            data.getValue("offset").jsonPrimitive.long.also { require(it >= 0) }, data.getValue("complete").jsonPrimitive.boolean)
    }

    private fun java.io.InputStream.readNBytesCompat(limit: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(4096)
        var remaining = limit
        while (remaining > 0) {
            val count = read(buffer, 0, minOf(remaining, buffer.size))
            if (count < 0) break
            output.write(buffer, 0, count)
            remaining -= count
        }
        return output.toByteArray()
    }

    suspend fun logout(profile: ServerProfile, session: AppSession): DataResult<Unit> = safe {
        val reply = request(profile.origin, "/api/logout", buildJsonObject {}, session)
        if (reply.status in listOf(200, 401)) DataResult.Ready(Unit)
        else DataResult.Failed("Server sign-out failed. You can revoke this app session in the web panel.")
    }
    suspend fun document(profile: ServerProfile, session: AppSession, path: String): DataResult<JsonElement> = safe {
        val reply = request(profile.origin, path, session = session)
        when (reply.status) {
            401 -> DataResult.SignInRequired
            200 -> DataResult.Ready(Json.parseToJsonElement(reply.body))
            else -> DataResult.Failed(runCatching { Json.parseToJsonElement(reply.body).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull()
                ?: "Server could not load this section (${reply.status}). Retry.")
        }
    }
    suspend fun action(profile: ServerProfile, session: AppSession, body: JsonObject): DataResult<JsonObject> = safe {
        val path = if (body["action"]?.jsonPrimitive?.content == "mobile_revoke") "/api/mobile/v1/revoke" else "/api/action"
        val reply = request(profile.origin, path, body, session)
        val data = runCatching { Json.parseToJsonElement(reply.body).jsonObject }.getOrDefault(JsonObject(emptyMap()))
        if (reply.status == 401) DataResult.SignInRequired
        else if (reply.status == 200 && data["ok"]?.jsonPrimitive?.booleanOrNull != false) DataResult.Ready(data)
        else DataResult.Failed(data["error"]?.jsonPrimitive?.content ?: data["out"]?.toString() ?: "Action failed (${reply.status}). Nothing is assumed to have succeeded.")
    }
}
