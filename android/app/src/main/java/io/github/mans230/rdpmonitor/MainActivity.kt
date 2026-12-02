package io.github.mans230.rdpmonitor

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.browser.customtabs.CustomTabsIntent
import androidx.core.net.toUri
import io.github.mans230.rdpmonitor.core.security.PHONE_INVITE_SCHEME
import io.github.mans230.rdpmonitor.ui.AppEntry
import io.github.mans230.rdpmonitor.ui.theme.RdpTheme
import io.github.mans230.rdpmonitor.ui.components.AppearanceShell

class MainActivity: ComponentActivity() {
    private val model: RdpViewModel by viewModels()
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState); enableEdgeToEdge()
        setContent { RdpTheme { AppearanceShell { AppEntry(model, ::openBrowser) } } }
        if (savedInstanceState == null || model.hasPendingPairing()) intent?.let(::handleLink)
    }
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); handleLink(intent) }

    private fun handleLink(source: Intent) {
        if (source.action != Intent.ACTION_VIEW) return
        val link = source.data ?: return
        // Do not retain an invitation or authorization code in the activity's Intent.
        setIntent(Intent(this, MainActivity::class.java))
        if (link.scheme != PHONE_INVITE_SCHEME) return
        when (link.host) {
            "pair" -> model.receivePairingLink(link.toString())
            "auth" -> model.callback(link.toString())
        }
    }
    override fun onStart() { super.onStart(); model.foreground(true) }
    override fun onStop() { model.foreground(false); super.onStop() }
    private fun openBrowser(url: String) {
        try { CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(this, url.toUri()) }
        catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(this, "Install a browser to use secure Passkey sign-in.", android.widget.Toast.LENGTH_LONG).show()
        }
    }
}
