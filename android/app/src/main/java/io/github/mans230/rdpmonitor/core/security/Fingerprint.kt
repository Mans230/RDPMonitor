package io.github.mans230.rdpmonitor.core.security

import java.security.MessageDigest

/** Lowercase, fixed-width hexadecimal; also used in existing storage names. */
internal fun phoneFingerprint(bytes: ByteArray): String {
    val hex = "0123456789abcdef"
    return buildString(64) {
        for (byte in MessageDigest.getInstance("SHA-256").digest(bytes)) {
            append(hex[(byte.toInt() and 255) ushr 4])
            append(hex[byte.toInt() and 15])
        }
    }
}
