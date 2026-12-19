package io.github.mans230.rdpmonitor.core.security

import java.net.URI
import java.util.Locale

object PrivateOrigin {
    private val label = Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?")

    fun parse(input: String): String {
        val uri = URI(input.trim())
        require(uri.scheme.equals("https", ignoreCase = true) && uri.rawUserInfo == null &&
            uri.rawQuery == null && uri.rawFragment == null && (uri.rawPath == "" || uri.rawPath == "/")) {
            "Use your server's private HTTPS address without a path, query, or fragment."
        }
        val host = uri.host?.lowercase(Locale.ROOT) ?: error("Enter a valid private HTTPS hostname.")
        val suffix = host.substringAfterLast('.')
        require(host.length <= 253 && '.' in host && !host.endsWith(".localhost") &&
            suffix.isNotEmpty() && suffix[0] in 'a'..'z' && host.split('.').all(label::matches)) {
            "Use a private DNS hostname, not a local address or IP literal."
        }
        val port = uri.port
        require((port == -1 && uri.rawAuthority.equals(host, ignoreCase = true)) ||
            (port in 1..65535 && uri.rawAuthority.equals("$host:$port", ignoreCase = true))) {
            "Enter a valid HTTPS port."
        }
        return if (port == -1 || port == 443) "https://$host" else "https://$host:$port"
    }

    fun sameServerUrl(origin: String, input: String): String {
        val uri = URI(input)
        val actual = parse("${uri.scheme}://${uri.rawAuthority}")
        require(actual == parse(origin) && uri.rawUserInfo == null && uri.rawFragment == null) {
            "The sign-in address does not belong to this server."
        }
        return uri.toASCIIString()
    }
}
