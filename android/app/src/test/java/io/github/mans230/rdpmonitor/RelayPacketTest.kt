package io.github.mans230.rdpmonitor

import io.github.mans230.rdpmonitor.ui.openReading
import java.security.KeyFactory
import java.security.spec.PKCS8EncodedKeySpec
import java.util.Base64
import org.junit.Assert.*
import org.junit.Test

@org.junit.runner.RunWith(org.robolectric.RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class RelayPacketTest {
    @Test fun windowsPacketRequiresMatchingVmSignatureAndFreshTime() {
        val (encoded, pin, packet) = javaClass.getResourceAsStream("/relay-fixture.txt")!!.bufferedReader().use { it.readLines() }
        val key = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(Base64.getDecoder().decode(encoded)))
        assertEquals(42.5, openReading("fixture", packet, pin, key, 1045).getDouble("cpu"), 0.0)
        val index = packet.indexOf('.') + 12
        val changed = packet.replaceRange(index, index+1, if (packet[index] == 'A') "B" else "A")
        assertTrue(runCatching { openReading("fixture", changed, pin, key, 1000) }.isFailure)
        assertTrue(runCatching { openReading("other", packet, pin, key, 1000) }.isFailure)
        assertTrue(runCatching { openReading("fixture", packet, "bad", key, 1000) }.isFailure)
        assertTrue(runCatching { openReading("fixture", packet, pin, key, 1046) }.isFailure)
    }
}
