package io.github.mans230.rdpmonitor.feature.more

import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import androidx.core.net.toUri
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import io.github.mans230.rdpmonitor.core.security.PrivateOrigin
import io.github.mans230.rdpmonitor.ui.components.*
import io.github.mans230.rdpmonitor.ui.theme.Muted

internal fun privateDesktopAddress(origin: String?, port: Int?): String? {
    if (origin == null || port == null || port !in 1..65535) return null
    val host = runCatching { java.net.URI(PrivateOrigin.parse(origin)).host }.getOrNull() ?: return null
    return "$host:$port"
}

@Composable
internal fun DesktopHandoff(origin: String?, port: Int?) {
    val endpoint = privateDesktopAddress(origin, port) ?: return
    val context = LocalContext.current
    var notice by remember(endpoint) { mutableStateOf<String?>(null) }
    CossPanel(inset = 14.dp) {
        Text("Remote desktop")
        Text(endpoint, color = Muted)
        CossButton(accent = true, onClick = {
            val intent = Intent(Intent.ACTION_VIEW, "rdp://full%20address=s:$endpoint".toUri())
                .setPackage("com.microsoft.rdc.androidx")
            try {
                context.startActivity(intent)
            } catch (_: ActivityNotFoundException) {
                notice = "Open the server address manually in Windows App."
            } catch (_: SecurityException) {
                notice = "Android could not open Windows App. Copy the address to connect manually."
            }
        }) { Text("Open Windows App") }
        CossTextButton(onClick = {
            context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("Remote desktop address", endpoint))
            notice = "Server address copied."
        }) { Text("Copy server address") }
        Text("Windows App uses your separate Windows credentials over the private network.", color = Muted)
        notice?.let { Text(it, color = Muted) }
    }
}
