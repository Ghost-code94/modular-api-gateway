package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.spi.SecretReference
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertNull

class EnvironmentSecretResolverTest {
    private val resolver = EnvironmentSecretResolver(
        mapOf("VALID_SECRET" to "value", "BLANK_SECRET" to " \t "),
    )

    @Test
    fun `resolves only explicit valid environment references`() {
        assertContentEquals("value".toCharArray(), resolver.resolve(SecretReference("env://VALID_SECRET")))
        assertNull(resolver.resolve(SecretReference("env://missing")))
        assertNull(resolver.resolve(SecretReference("file:///tmp/secret")))
        assertNull(resolver.resolve(SecretReference("env://VALID-SECRET")))
        assertNull(resolver.resolve(SecretReference("env://BLANK_SECRET")))
    }
}
