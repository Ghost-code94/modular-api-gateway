package io.github.ghostcode94.gateway.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class HostNormalizerTest {
    @Test
    fun `parses one canonical hostname and optional valid port`() {
        assertEquals(NormalizedAuthority("api.example", 8443), HostNormalizer.parseAuthority("API.EXAMPLE.:8443"))
        assertEquals("xn--tst-bma.example", HostNormalizer.parseAuthority("tést.example")?.host)
    }

    @Test
    fun `rejects ambiguous or malformed authorities`() {
        listOf(
            "",
            " api.example",
            "api.example ",
            "api.example:0",
            "api.example:65536",
            "api.example:80:evil",
            "api.example:",
            "user@api.example",
            "api.example/path",
            "api.example,attacker.example",
            "[::1]",
        ).forEach { authority -> assertNull(HostNormalizer.parseAuthority(authority), authority) }
    }
}
