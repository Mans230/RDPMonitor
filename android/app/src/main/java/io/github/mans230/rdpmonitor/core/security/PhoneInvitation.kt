package io.github.mans230.rdpmonitor.core.security

import java.net.URI

internal const val PHONE_INVITE_SCHEME = "io.github.mans230.rdpmonitor"

/** The invitation stays in memory until the user accepts or dismisses it. */
internal class PhoneInvitation private constructor(val origin: String, val token: String) {
    companion object {
        private val query = Regex("host=([a-zA-Z0-9.-]{1,253}(?::[0-9]{1,5})?)&invite=([A-Za-z0-9_-]{43})")

        fun parse(input: String): PhoneInvitation {
            require(input.length <= 384)
            val uri = URI(input)
            require(uri.scheme == PHONE_INVITE_SCHEME && uri.rawAuthority == "pair" &&
                uri.rawPath == "/confirm" && uri.rawFragment == null)
            val match = query.matchEntire(uri.rawQuery.orEmpty()) ?: error("Invalid pairing link.")
            return PhoneInvitation(PrivateOrigin.parse("https://${match.groupValues[1]}"), match.groupValues[2])
        }
    }
}
