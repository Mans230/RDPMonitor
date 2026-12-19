package io.github.mans230.rdpmonitor.feature.files

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.AppState
import io.github.mans230.rdpmonitor.RdpViewModel
import io.github.mans230.rdpmonitor.core.model.*
import io.github.mans230.rdpmonitor.core.network.PanelApi
import io.github.mans230.rdpmonitor.feature.more.DirectoryRow
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.Muted
import io.github.mans230.rdpmonitor.ui.theme.Rule
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import java.io.File
import java.io.RandomAccessFile
import java.util.UUID

internal sealed class Transfer(val temp: File) {
    class Download(temp: File, val root: TransferRoot, val entry: TransferEntry, val output: Uri) : Transfer(temp) {
        var tag: String? = entry.etag
    }
    class Upload(temp: File, val root: TransferRoot, val path: String, val input: Uri) : Transfer(temp) {
        var name: String? = null
        var id: String? = null
        var stagedSize: Long? = null
    }
}

internal data class Progress(val current: Long = 0, val total: Long? = null) {
    val fraction get() = total?.takeIf { it > 0 }?.let { (current.toDouble() / it).toFloat().coerceIn(0f, 1f) }
}

@Composable
private fun FilesRecovery(result: DataResult<*>?, administration: Boolean, onSignIn: () -> Unit,
                          onAdministration: () -> Unit, retry: () -> Unit) {
    CossPanel(inset = 12.dp) {
        when (result) {
            null -> {
                Text("Checking transfers")
                LinearProgressIndicator(Modifier.fillMaxWidth())
                return@CossPanel
            }
            DataResult.SignInRequired -> {
                Text("Session ended")
                CossButton(onClick = onSignIn) { Text("Sign in again") }
                return@CossPanel
            }
            DataResult.PairingUnavailable, is DataResult.Ready -> {
                Text("Transfers unavailable")
                Text("On Windows, enable file transfers and set up mobile-transfers. Older servers may need an update.", color = Muted)
            }
            is DataResult.Failed -> {
                Text(result.message)
                if (result.accessDenied) {
                    if (administration) CossButton(onClick = onSignIn) { Text("Sign in again") }
                    else CossButton(onClick = onAdministration) { Text("Request administration") }
                }
            }
        }
        CossTextButton(onClick = retry) { Text("Check again") }
    }
}

@Composable
internal fun ServerFilesScreen(state: AppState, model: RdpViewModel, focus: SearchHit? = null,
    onFocusConsumed: () -> Unit = {}) {
    val client = remember(state.selected?.id, state.selected?.origin, state.connected, state.demo, state.administration) {
        if (state.connected && !state.demo) model.filesConnection() else null
    }
    if (client == null) {
        Notice(if (state.demo) "Connect to a real server to transfer files." else "Reconnect to open server files.")
    } else key(client) {
        ConnectedFiles(client, state.administration, { model.reconnect() }, { model.reconnect(management = true) },
            focus = focus, onFocusConsumed = onFocusConsumed)
    }
}

@Composable internal fun ConnectedFiles(client: PanelApi.FilesConnection, administration: Boolean, onSignIn: () -> Unit, onAdministration: () -> Unit,
    focus: SearchHit? = null, onFocusConsumed: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var limits by remember { mutableStateOf<DataResult<TransferLimits>?>(null) }
    val transferLimits = (limits as? DataResult.Ready)?.value
    val root = transferLimits?.roots?.firstOrNull()
    var path by remember { mutableStateOf("") }
    var listing by remember(root, path) { mutableStateOf<DataResult<TransferPage>?>(null) }
    var cursor by remember(root, path) { mutableStateOf<String?>(null) }
    val page = (listing as? DataResult.Ready)?.value
    val loading = listing == null || cursor != null
    var searchMatch by remember { mutableStateOf<SearchHit?>(null) }
    var busy by remember { mutableStateOf(false) }
    var draft by remember { mutableStateOf<Transfer?>(null) }
    var chooseDownload by remember { mutableStateOf<TransferEntry?>(null) }
    var resultMessage by remember { mutableStateOf<String?>(null) }
    val progressFlow = remember { MutableStateFlow(Progress()) }
    val progress by progressFlow.collectAsState()

    fun scratch() = File(context.cacheDir, "rdp-transfer-${UUID.randomUUID()}.part")

    fun clearResult() {
        resultMessage = null
        progressFlow.value = Progress()
    }

    fun runTransfer(task: Transfer) {
        val allowed = transferLimits
        if (busy || allowed == null) {
            task.temp.delete()
            return
        }
        draft = task
        busy = true
        resultMessage = null
        scope.launch {
            val result = try {
                when (task) {
                    is Transfer.Download -> download(client, context.contentResolver, task, progressFlow)
                    is Transfer.Upload -> upload(client, context.contentResolver, task, allowed, progressFlow)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                DataResult.Failed("Could not read or write the selected document. Check storage and retry.")
            } finally {
                busy = false
            }
            if (result is DataResult.Ready) {
                resultMessage = if (task is Transfer.Download) "Download saved." else "Upload complete."
                draft = null
                if (task is Transfer.Upload) listing = null
            } else resultMessage = transferMessage(result)
        }
    }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        val entry = chooseDownload
        val active = root
        chooseDownload = null
        if (uri?.scheme == ContentResolver.SCHEME_CONTENT && entry != null && active != null) {
            progressFlow.value = Progress(total = entry.size)
            runTransfer(Transfer.Download(scratch(), active, entry, uri))
        }
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        val active = root
        if (uri?.scheme == ContentResolver.SCHEME_CONTENT && active?.canUpload == true) {
            progressFlow.value = Progress()
            runTransfer(Transfer.Upload(scratch(), active, path, uri))
        }
    }

    draft?.let { task -> DisposableEffect(task) { onDispose { task.temp.delete() } } }
    LaunchedEffect(client, limits == null) {
        if (limits == null) limits = client.limits()
    }
    val active = root
    if (active == null) {
        FilesRecovery(limits, administration, onSignIn, onAdministration) { limits = null }
        return
    }

    LaunchedEffect(root, focus) {
        val hit = focus?.takeIf { it.kind == SearchKind.File } ?: return@LaunchedEffect
        if (hit.root != null && hit.root != active.id) { onFocusConsumed(); return@LaunchedEffect }
        val target = hit.path.orEmpty()
        path = if (hit.folder) target else target.substringBeforeLast('/', "")
        searchMatch = hit
        onFocusConsumed()
    }

    LaunchedEffect(client, active, path, cursor, listing == null) {
        if (!loading) return@LaunchedEffect
        val next = cursor
        val result = client.folder(active.id, path, next)
        listing = if (result is DataResult.Ready) {
            val entries = (page?.entries.orEmpty() + result.value.entries).distinctBy { it.path }
            DataResult.Ready(TransferPage(entries, result.value.nextCursor?.takeUnless { it == next }))
        } else result
        cursor = null
    }

    fun goUp() {
        clearResult()
        searchMatch = null
        path = path.substringBeforeLast('/', "")
    }
    BackHandler(enabled = path.isNotEmpty() && draft == null) { goUp() }

    if (listing != null && page == null && draft == null) {
        if (path.isNotEmpty()) CossTextButton(onClick = ::goUp) { Text("Up one folder") }
        val failure = if (listing == DataResult.PairingUnavailable)
            DataResult.Failed("Folder unavailable. Check the folder on Windows.") else listing
        FilesRecovery(failure, administration, onSignIn, onAdministration) { listing = null }
        return
    }
    CossPanel(inset = 12.dp) {
        Text(if (path.isBlank()) active.name else path.replace("/", " / "), style = MaterialTheme.typography.bodyMedium)
        searchMatch?.let { Text("Opened from search: ${it.title}", color = Muted, style = MaterialTheme.typography.bodySmall) }
        if (page != null && !active.canUpload) {
            Text("Read-only access. Uploading needs an owner-approved administration connection.",
                color = Muted, style = MaterialTheme.typography.bodySmall)
            if (!administration) CossTextButton(onClick = onAdministration) { Text("Request administration") }
        }
        if (path.isNotEmpty()) CossTextButton(onClick = ::goUp, enabled = !busy && draft == null) { Text("Up one folder") }
        if (page != null && active.canUpload) CossButton(onClick = { pick.launch(arrayOf("*/*")) }, enabled = !loading && !busy && draft == null) { Text("Upload file") }
        CossTextButton(onClick = { clearResult(); listing = null }, enabled = !busy && !loading && draft == null) { Text("Refresh folder") }
    }

    if (busy || draft != null || resultMessage != null) CossPanel(inset = 12.dp) {
        Text(resultMessage ?: "Transferring file", style = MaterialTheme.typography.titleMedium)
        if (busy) {
            val fraction = progress.fraction
            if (fraction == null) LinearProgressIndicator(Modifier.fillMaxWidth())
            else LinearProgressIndicator(progress = { fraction }, modifier = Modifier.fillMaxWidth())
        }
        progress.total?.let { Text("${bytes(progress.current)} of ${bytes(it)}", color = Muted) }
        val pending = draft
        if (pending != null) {
            Text(if (busy) "Keep this screen open to resume after a connection drop."
                else "This transfer stopped before it finished.", color = Muted, style = MaterialTheme.typography.bodySmall)
            if (!busy) {
                CossButton(onClick = { runTransfer(pending) }) { Text("Resume transfer") }
                CossTextButton(onClick = { draft = null; clearResult() }) { Text("Discard partial transfer") }
            }
        } else if (!busy) {
            CossTextButton(onClick = ::clearResult) { Text("Dismiss") }
        }
    }

    val entries = page?.entries.orEmpty()
    if (loading && entries.isEmpty()) LoadingList(Modifier.padding(vertical = 8.dp))
    else if (entries.isEmpty()) EmptyState("Folder is empty", "This server folder has no files to show.")
    else if (entries.isNotEmpty()) CossPanel(modifier = pageMotion(path, fade = false), inset = 12.dp) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
            itemsIndexed(entries, key = { _, entry -> entry.path }) { index, entry ->
                Column(Modifier.staggered(index, maxIndex = 7)) {
                    DirectoryRow(entry.name) {
                        if (busy || draft != null || loading) return@DirectoryRow
                        if (entry.folder) {
                            clearResult()
                            searchMatch = null
                            path = entry.path
                        } else if (entry.size == null || entry.size !in 0..transferLimits.maxBytes) {
                            resultMessage = "This file is unavailable or exceeds the transfer limit."
                        } else {
                            chooseDownload = entry
                            save.launch(entry.name)
                        }
                    }
                    if (!entry.folder) Text("${bytes(entry.size)}  /  Download", color = Muted,
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(bottom = 6.dp))
                    HorizontalDivider(color = Rule)
                }
            }
        }
        page?.nextCursor?.let { next ->
            CossTextButton(enabled = !loading && draft == null, onClick = { cursor = next }) {
                Text(if (loading) "Loading more..." else "Load more")
            }
        }
    }
}

private suspend fun download(client: PanelApi.FilesConnection, resolver: ContentResolver, task: Transfer.Download,
    progress: MutableStateFlow<Progress>): DataResult<Unit> {
    val size = task.entry.size ?: return DataResult.Failed("The server did not report this file's size.")
    progress.value = Progress(task.temp.length(), size)
    val result = client.download(task.root.id, task.entry, task.temp, task.tag, { task.tag = it }) { progress.value = Progress(it, size) }
    if (result !is DataResult.Ready) return result
    withContext(Dispatchers.IO) {
        val output = requireNotNull(resolver.openOutputStream(task.output, "wt"))
        output.use { stream -> task.temp.inputStream().use { input -> input.copyTo(stream) } }
    }
    return DataResult.Ready(Unit)
}

internal suspend fun upload(client: PanelApi.FilesConnection, resolver: ContentResolver, task: Transfer.Upload,
    limits: TransferLimits, progress: MutableStateFlow<Progress>): DataResult<Unit> {
    if (task.name == null) {
        val staged = withContext(Dispatchers.IO) {
            val filename = resolver.query(task.input, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null } ?: error("No document name.")
            require(filename.isNotBlank())
            val context = currentCoroutineContext()
            requireNotNull(resolver.openInputStream(task.input)).use { input ->
                task.temp.outputStream().use { out ->
                    val buffer = ByteArray(64 * 1024)
                    var size = 0L
                    while (true) {
                        context.ensureActive()
                        val count = input.read(buffer)
                        if (count < 0) break
                        size += count
                        if (size > limits.maxBytes) return@withContext null
                        out.write(buffer, 0, count)
                    }
                    filename to size
                }
            }
        } ?: return DataResult.Failed("This file exceeds the transfer limit.")
        task.name = staged.first
        task.stagedSize = staged.second
    }
    if (!task.temp.isFile) return DataResult.Failed("The staged upload is missing. Select the file again.")
    val expectedSize = task.stagedSize ?: task.temp.length().also { task.stagedSize = it }
    if (task.temp.length() != expectedSize)
        return DataResult.Failed("The staged upload is incomplete. Select the file again.")
    val size = expectedSize
    if (size > limits.maxBytes) return DataResult.Failed("This file exceeds the transfer limit.")
    suspend fun beginUpload(): DataResult<RemoteUpload> =
        when (val started = client.startUpload(task.root.id, task.path, task.name.orEmpty(), size)) {
            is DataResult.Ready -> {
                task.id = started.value.id
                DataResult.Ready(started.value.upload)
            }
            is DataResult.Failed -> started
            DataResult.PairingUnavailable -> DataResult.PairingUnavailable
            DataResult.SignInRequired -> DataResult.SignInRequired
        }
    // An expired upload record can be staged again from the local copy. An expired session
    // requires sign-in instead; it must never trigger a new upload automatically.
    val existing = task.id
    val status: DataResult<RemoteUpload> = if (existing == null) beginUpload() else
        when (val resumed = client.uploadStatus(existing)) {
            DataResult.PairingUnavailable -> beginUpload()
            else -> resumed
        }
    val remote = when (status) {
        is DataResult.Ready -> status.value
        is DataResult.Failed -> return status
        DataResult.PairingUnavailable -> return DataResult.PairingUnavailable
        DataResult.SignInRequired -> return DataResult.SignInRequired
    }
    var offset = remote.offset
    if (offset !in 0..size || remote.complete != (offset == size)) return DataResult.Failed("The server returned an invalid upload position.")
    progress.value = Progress(offset, size)
    val id = task.id ?: error("No upload ID.")
    val buffer = ByteArray(limits.chunkBytes)
    while (offset < size) {
        val count = minOf(buffer.size.toLong(), size - offset).toInt()
        withContext(Dispatchers.IO) {
            RandomAccessFile(task.temp, "r").use { input ->
                input.seek(offset)
                input.readFully(buffer, 0, count)
            }
        }
        when (val sent = client.uploadChunk(id, offset, buffer, count)) {
            is DataResult.Ready -> {
                val receipt = sent.value
                if (receipt.offset != offset + count || receipt.complete != (receipt.offset == size))
                    return DataResult.Failed("The upload position changed. Resume to check the server's receipt.")
                offset = receipt.offset
                progress.value = Progress(offset, size)
            }
            is DataResult.Failed -> return sent
            DataResult.PairingUnavailable -> return DataResult.PairingUnavailable
            DataResult.SignInRequired -> return DataResult.SignInRequired
        }
    }
    return DataResult.Ready(Unit)
}

private fun transferMessage(result: DataResult<*>) = when (result) {
    DataResult.PairingUnavailable -> "File or transfer unavailable. Refresh the folder and try again."
    DataResult.SignInRequired -> "Reconnect to the server to use its files."
    is DataResult.Failed -> result.message
    is DataResult.Ready -> ""
}
