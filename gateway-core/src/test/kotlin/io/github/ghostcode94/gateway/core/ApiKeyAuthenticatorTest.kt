package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.spi.AuthenticationResult
import io.github.ghostcode94.gateway.spi.RequestMetadata
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

class ApiKeyAuthenticatorTest {
    private fun authenticator() = ApiKeyAuthenticator(
        headerName = "X-API-Key",
        secret = "correct-secret".toCharArray(),
        subject = "test-client",
        scopes = setOf("echo:read"),
    )

    @Test
    fun `distinguishes missing invalid duplicate and valid credentials`() = runBlocking {
        assertIs<AuthenticationResult.MissingCredentials>(authenticator().authenticate(request(emptyMap())))
        assertIs<AuthenticationResult.InvalidCredentials>(
            authenticator().authenticate(request(mapOf("x-api-key" to listOf("wrong")))),
        )
        assertIs<AuthenticationResult.InvalidCredentials>(
            authenticator().authenticate(request(mapOf("X-API-Key" to listOf("correct-secret", "second")))),
        )
        assertIs<AuthenticationResult.InvalidCredentials>(
            authenticator().authenticate(
                request(
                    mapOf(
                        "X-API-Key" to listOf("correct-secret"),
                        "x-api-key" to listOf("second"),
                    ),
                ),
            ),
        )

        val result = authenticator().authenticate(request(mapOf("x-API-key" to listOf("correct-secret"))))
        val identity = assertIs<AuthenticationResult.Authenticated>(result).identity
        assertEquals("test-client", identity.subject)
        assertEquals(setOf("echo:read"), identity.scopes)
    }

    private fun request(headers: Map<String, List<String>>) = RequestMetadata(
        method = "GET",
        host = "api.local",
        path = "/api",
        headers = headers,
    )
}
