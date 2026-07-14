package io.github.ghostcode94.gateway.runtime.ktor

import io.github.ghostcode94.gateway.config.NormalizedAuthority
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class RequestAuthorityResolverTest {
    @Test
    fun `requires one raw Host header for HTTP 1`() {
        assertEquals(
            NormalizedAuthority("api.example", 8443),
            RequestAuthorityResolver.resolve(listOf("API.EXAMPLE:8443")),
        )
        assertNull(RequestAuthorityResolver.resolve(emptyList()))
        assertNull(
            RequestAuthorityResolver.resolve(listOf("api.example", "attacker.example")),
        )
    }
}
