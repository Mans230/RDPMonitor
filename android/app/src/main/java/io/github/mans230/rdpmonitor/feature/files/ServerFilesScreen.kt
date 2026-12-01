package io.github.mans230.rdpmonitor.feature.files

import android.content.ContentResolver
import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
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
    }
}

internal data class Progress(val current: Long = 0, val total: Long? = null) {
    val fraction get() = total?.takeIf { it > 0 }?.let { (current.toDouble() / it).toFloat().coerceIn(0f, 1f) }
}

/**
 * The action that actually clears a server state, so a denied or unconfigured page is never a dead
 * end. Labels match the management screen so one action reads the same everywhere.
 */
private enum class FilesFix(val label: String) { SignIn("Sign in again"), Administration("Approve administration for this server"), Refresh("Check again") }

private data class FilesNotice(val headline: String, val detail: String, val fixes: List<FilesFix>)

/**
 * One honest line per server state. An unconfigured server, a session this server denies and a
 * monitoring grant that can only read are different situations with different fixes.
 */
private fun filesNotice(info: DataResult<TransferLimits>?, administration: Boolean): FilesNotice = when {
    info == null -> FilesNotice("Checking transfers", "Reading this server's transfer settings.", listOf(FilesFix.Refresh))
    info is DataResult.Ready -> FilesNotice("No transfer folders are available",
        "The Windows owner has to prepare the dedicated transfer folder before files can be listed.", listOf(FilesFix.Refresh))
    info is DataResult.SignInRequired -> FilesNotice("Session ended", "Sign in again to use this server's files.", listOf(FilesFix.SignIn))
    info is DataResult.PairingUnavailable -> FilesNotice("Transfers are not enabled here",
        "This server has no file-transfer API. On Windows, create the transfer folder, enable mobile file transfers and restart the panel.",
        listOf(FilesFix.Refresh))
    info is DataResult.Failed -> FilesNotice(info.message,
        if (administration) "This server refused the file request. Nothing was transferred."
        else "A monitoring connection can browse and download only. Uploading or changing files needs an owner-approved administration connection.",
        if (administration) listOf(FilesFix.Refresh) else listOf(FilesFix.Administration, FilesFix.Refresh))
    else -> FilesNotice("Transfers are unavailable", "This server refused the file request. Nothing was transferred.", listOf(FilesFix.Refresh))
}

@Composable
internal fun ServerFilesScreen(state: AppState, model: RdpViewModel) {
    val client = remember(state.selected?.id, state.connected, state.demo, state.administration) {
        if (state.connected && !state.demo) model.filesConnection() else null
    }
    if (client == null) {
        Notice(if (state.demo) "Connect to a real server to transfer files." else "Reconnect to open server files.")
    } else key(state.selected?.id) {
        ConnectedFiles(client, state.administration, model)
    }
}

@Composable private fun ConnectedFiles(client: PanelApi.FilesConnection, administration: Boolean, model: RdpViewModel) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var reload by remember { mutableIntStateOf(0) }
    var recheck by remember { mutableIntStateOf(0) }
    var limits by remember { mutableStateOf<DataResult<TransferLimits>?>(null) }
    var root by remember { mutableStateOf<TransferRoot?>(null) }
    var path by remember { mutableStateOf("") }
    var entries by remember { mutableStateOf<List<TransferEntry>>(emptyList()) }
    var nextCursor by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var loading by remember { mutableStateOf(false) }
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

    fun runFix(fix: FilesFix) {
        when (fix) {
            FilesFix.SignIn -> model.reconnect()
            FilesFix.Administration -> model.reconnect(management = true)
            FilesFix.Refresh -> { clearResult(); recheck++ }
        }
    }

    fun runTransfer(task: Transfer) {
        val allowed = (limits as? DataResult.Ready)?.value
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
                if (task is Transfer.Upload) reload++
            } else resultMessage = transferMessage(result, limits is DataResult.Ready)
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
    LaunchedEffect(client, recheck) {
        limits = client.limits()
        root = (limits as? DataResult.Ready)?.value?.roots?.firstOrNull()
    }

    suspend fun load(active: TransferRoot, directory: String, cursor: String? = null) {
        loading = true
        error = null
        try {
            when (val page = client.folder(active.id, directory, cursor)) {
                is DataResult.Ready -> {
                    entries = (if (cursor == null) page.value.entries else entries + page.value.entries).distinctBy { it.path }
                    nextCursor = page.value.nextCursor?.takeUnless { it == cursor }
                }
                else -> error = transferMessage(page, limits is DataResult.Ready)
            }
        } finally { loading = false }
    }
    LaunchedEffect(client, root, path, reload) {
        entries = emptyList()
        nextCursor = null
        root?.let { load(it, path) }
    }

    val active = root
    val transferLimits = (limits as? DataResult.Ready)?.value
    if (active == null || transferLimits == null) {
        val files = filesNotice(limits, administration)
        CossPanel(inset = 12.dp) {
            Text(files.headline, style = MaterialTheme.typography.titleMedium)
            Text(files.detail, color = Muted, style = MaterialTheme.typography.bodySmall)
            files.fixes.forEach { fix -> CossTextButton(onClick = { runFix(fix) }) { Text(fix.label) } }
        }
        return
    }

    fun goUp() {
        clearResult()
        path = path.substringBeforeLast('/', "")
    }
    BackHandler(enabled = path.isNotEmpty() && draft == null) { goUp() }

    CossPanel(inset = 12.dp) {
        Text(if (path.isBlank()) active.name else path.replace("/", " / "), style = MaterialTheme.typography.bodyMedium)
        if (!active.canUpload) {
            Text("Read-only access. Uploading needs an owner-approved administration connection.",
                color = Muted, style = MaterialTheme.typography.bodySmall)
            CossTextButton(onClick = { runFix(FilesFix.Administration) }) { Text(FilesFix.Administration.label) }
        }
        if (path.isNotEmpty()) CossTextButton(onClick = ::goUp, enabled = !busy && draft == null) { Text("Up one folder") }
        if (active.canUpload) CossButton(onClick = { pick.launch(arrayOf("*/*")) }, enabled = !busy && draft == null) { Text("Upload file") }
        CossTextButton(onClick = { clearResult(); reload++ }, enabled = !busy && !loading) { Text("Refresh folder") }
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

    error?.let { Notice(it, true) }
    if (loading && entries.isEmpty()) Text("Loading folder.", color = Muted)
    else if (entries.isEmpty() && error == null) Text("This folder is empty.", color = Muted)
    else if (entries.isNotEmpty()) CossPanel(modifier = pageMotion(path, fade = false), inset = 12.dp) {
        LazyColumn(Modifier.fillMaxWidth().heightIn(max = 400.dp)) {
            items(entries, key = { it.path }) { entry ->
                Column {
                    DirectoryRow(entry.name) {
                        if (busy || draft != null || loading) return@DirectoryRow
                        if (entry.folder) {
                            clearResult()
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
        nextCursor?.let { cursor ->
            CossTextButton(enabled = !loading && !busy, onClick = { val directory = path; scope.launch { load(active, directory, cursor) } }) { Text("Load more") }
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
        val name = withContext(Dispatchers.IO) {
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
                }
            }
            filename
        } ?: return DataResult.Failed("This file exceeds the transfer limit.")
        task.name = name
    }
    val size = task.temp.length()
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

/**
 * One honest line per transfer failure. Once this server has answered the transfer API, a later
 * "unavailable" reply means the file, folder or upload record is gone, not that transfers are missing.
 */
private fun transferMessage(result: DataResult<*>, apiPresent: Boolean) = when (result) {
    DataResult.PairingUnavailable -> if (apiPresent)
        "The requested file, folder or upload is no longer available. Refresh the folder and try again."
        else "This server does not offer file transfers yet."
    DataResult.SignInRequired -> "Reconnect to the server to use its files."
    is DataResult.Failed -> result.message
    is DataResult.Ready -> ""
}
