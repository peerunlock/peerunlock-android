package org.peerunlock.android

import org.junit.Assert.assertThrows
import org.junit.Test

class ServerTest {
    private val server = SavedServer("test", "Lab", "ac".repeat(32), null)

    @Test fun acceptsCanonicalPinsAndNumericSockets() {
        for (address in listOf(null, "192.0.2.1:1", "[2001:db8::1]:65535")) {
            server.copy(direct = address).validate()
        }
    }

    @Test fun rejectsAmbiguousPinsAndNonNumericRoutes() {
        for (pin in listOf(server.pin.uppercase(), "a".repeat(63), "g".repeat(64))) {
            assertThrows(IllegalArgumentException::class.java) { server.copy(pin = pin).validate() }
        }
        for (address in listOf("host.invalid:61212", "::1:80", "256.0.0.1:80", "192.0.2.1:0",
            "[::g]:80", "192.0.2.1:65536", "192.0.2.1")) {
            assertThrows(IllegalArgumentException::class.java) { server.copy(direct = address).validate() }
        }
    }
}
