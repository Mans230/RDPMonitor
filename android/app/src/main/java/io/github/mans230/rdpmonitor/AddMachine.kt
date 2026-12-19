package io.github.mans230.rdpmonitor

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.delay
import android.os.PersistableBundle
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.mans230.rdpmonitor.ui.components.PageTitle
import io.github.mans230.rdpmonitor.ui.theme.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/** Only fixed syntax and validated values can reach the Windows shell. No Google token is copied. */
internal fun setupCommand(origin: String, cert: String, ticket: String, sha256: String): String {
    require(origin.matches(Regex("https://[a-zA-Z0-9.-]+:18443")))
    require(cert.matches(Regex("[A-Za-z0-9+/]{120,3000}={0,2}")))
    require(ticket.matches(Regex("[a-zA-Z0-9_-]{43}")))
    require(sha256.matches(Regex("[a-fA-F0-9]{64}")))
    val lines = cert.chunked(64).joinToString("','")
    return """powershell.exe -NoProfile -ExecutionPolicy RemoteSigned -Command "${'$'}ErrorActionPreference='Stop'; if(-not ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)){throw 'Open CMD as administrator'}; ${'$'}d=New-Item -ItemType Directory -Path (Join-Path ${'$'}env:TEMP ([guid]::NewGuid())); Push-Location -LiteralPath ${'$'}d.FullName; try { Set-Content -Encoding Ascii -Path monitor.pem -Value @('-----BEGIN CERTIFICATE-----','$lines','-----END CERTIFICATE-----'); curl.exe -q -fsS --cacert monitor.pem -H 'X-VM-Link: $ticket' --max-time 180 -o monitor.zip '$origin/google/windows.zip'; if(${'$'}LASTEXITCODE -or (Get-FileHash monitor.zip -Algorithm SHA256).Hash -ne '$sha256'){throw 'Download verification failed'}; Add-Type -AssemblyName System.IO.Compression.FileSystem; [IO.Compression.ZipFile]::ExtractToDirectory((Join-Path ${'$'}d.FullName 'monitor.zip'),(Join-Path ${'$'}d.FullName 'app')); & .\app\install-account.ps1 -Ticket '$ticket' } finally { Pop-Location; if(${'$'}d.Parent.FullName -eq (Get-Item -LiteralPath ${'$'}env:TEMP).FullName -and ${'$'}d.Name -match '^[0-9a-f-]{36}${'$'}'){Remove-Item -LiteralPath ${'$'}d.FullName -Recurse -Force} }"""".trim()
}

internal data class Invitation(val command: String?, val pending: Boolean, val expiresIn: Int)

@Composable
internal fun AddMachine(load: suspend (Boolean) -> Invitation, confirm: suspend (String) -> Unit,
                        close: () -> Unit, expired: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var invitation by remember { mutableStateOf<Invitation?>(null) }
    var remaining by remember { mutableIntStateOf(0) }
    var code by remember { mutableStateOf("") }
    var copied by remember { mutableStateOf(false) }
    var submitting by remember { mutableStateOf(false) }
    var loading by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    fun failure(e: Exception) {
        if (e is CancellationException) throw e
        when ((e as? Rejected)?.status) {
            401, 403 -> expired()
            409 -> error = "Run the command on Windows before entering the code."
            422 -> error = "That code didn’t match. Check the six digits in PowerShell."
            507 -> error = "VM limit reached. Disconnect a VM before linking another."
            410, 429 -> {
                invitation = null
                error = "This code is no longer valid. Get a new command and run it again."
            }
            else -> error = "Couldn’t reach the monitor. Check your connection and try again."
        }
    }
    LaunchedEffect(attempt) {
        loading = true
        error = null
        code = ""
        copied = false
        try { invitation = load(attempt > 0) }
        catch (e: Exception) { failure(e) }
        finally { loading = false }
    }
    LaunchedEffect(invitation) {
        val active = invitation ?: return@LaunchedEffect
        val deadline = SystemClock.elapsedRealtime() + active.expiresIn.coerceIn(0, 600) * 1000L
        while (true) {
            val left = deadline - SystemClock.elapsedRealtime()
            if (left <= 0) break
            remaining = ((left + 59999) / 60000).toInt()
            delay(minOf(left, 15000L))
        }
        invitation = null
        error = "This command expired. Get a new command and run it again."
    }
    BackHandler { if (!submitting) close() }
    Surface(Modifier.fillMaxSize(), color = Ground) {
        Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding(), contentAlignment = Alignment.TopCenter) {
            Column(Modifier.widthIn(max = 540.dp).fillMaxSize().verticalScroll(rememberScrollState()).padding(22.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                IconButton(onClick = close, enabled = !submitting) {
                    Icon(Icons.AutoMirrored.Outlined.ArrowBack, "Back to My VMs")
                }
                PageTitle("Add server", "Run this command only on a Windows server you own.")
                Spacer(Modifier.height(6.dp))
                Text("1   Install on Windows", style = MaterialTheme.typography.titleMedium)
                val active = invitation
                val value = active?.command
                Text(if (active?.pending == true) "Setup has started. Use the code in PowerShell. If setup closed, rerun the command or request a new one."
                    else "Open Command Prompt as administrator. Paste the command and press Enter.", color = Muted)
                if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                else if (active != null) {
                    if (value != null) OutlinedButton(modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp), onClick = {
                        val clip = ClipData.newPlainText("RDPMonitor setup", value)
                        if (Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply {
                            putBoolean("android.content.extra.IS_SENSITIVE", true)
                        }
                        (context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(clip)
                        copied = true
                    }) {
                        Icon(if (copied) Icons.Outlined.Check else Icons.Outlined.ContentCopy, null, Modifier.size(18.dp))
                        Spacer(Modifier.width(10.dp))
                        Text(if (copied) "Copied · Copy again" else "Copy command")
                    }
                    Text("Private to this sign-in · $remaining min left", color = Muted, style = MaterialTheme.typography.bodySmall)
                    HorizontalDivider(color = Rule, modifier = Modifier.padding(vertical = 8.dp))
                    Text("2   Confirm this VM", style = MaterialTheme.typography.titleMedium)
                    Text("Enter the six-digit code shown in PowerShell.", color = Muted)
                    OutlinedTextField(code, {
                        code = it.filter { ch -> ch in '0'..'9' }.take(6)
                        error = null
                    }, modifier = Modifier.fillMaxWidth().testTag("vm-code"), singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        textStyle = MaterialTheme.typography.titleLarge.copy(fontFamily = FontFamily.Monospace, letterSpacing = 6.sp),
                        enabled = !submitting, label = { Text("Confirmation code") })
                }
                error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                if (active != null) {
                    Button(modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = AccentFill, contentColor = OnAccent),
                        enabled = code.length == 6 && !submitting, onClick = {
                            submitting = true
                            error = null
                            scope.launch {
                                try { confirm(code); close() }
                                catch (e: Exception) { failure(e) }
                                finally { submitting = false }
                            }
                        }) { Text(if (submitting) "Confirming…" else "Confirm VM") }
                }
                if (!loading) TextButton(onClick = { invitation = null; attempt++ }, enabled = !submitting,
                    modifier = Modifier.align(Alignment.CenterHorizontally)) { Text("Get a new command") }
            }
        }
    }
}
