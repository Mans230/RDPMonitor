package io.github.mans230.rdpmonitor

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import io.github.mans230.rdpmonitor.ui.theme.Muted
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun GooglePushControl(api: MonitorApi, token: String, available: Boolean) {
    if (!BuildConfig.GOOGLE_PUSH) return
    val context = LocalContext.current
    val app = context.applicationContext
    val binding = remember(token) { googlePushBinding(token) }
    var enabled by remember(binding) { mutableStateOf(googlePushEnabled(app, binding)) }
    if (!available && !enabled) return
    val scope = rememberCoroutineScope()
    var busy by remember(binding) { mutableStateOf(false) }
    var blocked by remember(binding) { mutableStateOf(false) }
    var error by remember(binding) { mutableStateOf<String?>(null) }

    LifecycleResumeEffect(binding, available) {
        val allowed = googlePushAllowed(app)
        if (enabled || allowed) blocked = !allowed
        if (enabled && allowed && available) syncGooglePush(app)
        onPauseOrDispose { }
    }

    fun change(enable: Boolean) {
        if (busy) return
        if (enable && !googlePushAllowed(app)) {
            blocked = true
            return
        }
        busy = true
        error = null
        scope.launch {
            try {
                setGooglePush(app, api, token, enable)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                error = if (enable) "Couldn’t enable alerts. Check your connection and try again."
                    else "Alerts are off here. Removal will retry when connected."
            } finally {
                enabled = googlePushEnabled(app, binding)
                busy = false
            }
        }
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && available) change(true) else blocked = true
    }
    Column {
        Text(when {
            !available -> "Incident alerts are unavailable on the server."
            blocked -> "Allow notifications in Android settings for incident alerts."
            enabled -> "Alerts are on for new and resolved incidents."
            else -> "Get private alerts through Google when incidents open or resolve."
        }, color = Muted, style = MaterialTheme.typography.bodyMedium)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        if (blocked) {
            TextButton(onClick = {
                val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName)
                context.startActivity(intent)
            }) { Text("Notification settings") }
        }
        if (enabled || !blocked) {
            OutlinedButton(enabled = !busy, onClick = {
                if (!enabled && Build.VERSION.SDK_INT >= 33 && ContextCompat.checkSelfPermission(
                    app, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else change(!enabled)
            }) {
                Text(when {
                    busy -> "Updating alerts…"
                    enabled -> "Turn off incident alerts"
                    else -> "Turn on incident alerts"
                })
            }
        }
    }
}
