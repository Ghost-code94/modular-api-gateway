package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.spi.AuthenticationResult
import io.github.ghostcode94.gateway.spi.Authenticator
import io.github.ghostcode94.gateway.spi.Identity
import io.github.ghostcode94.gateway.spi.RequestMetadata
import java.security.MessageDigest

class ApiKeyAuthenticator(
    val headerName: String,
    secret: CharArray,
    private val subject: String,
    private val scopes: Set<String> = emptySet(),
) : Authenticator {
    private val expectedDigest: ByteArray = digest(secret.concatToString()).also {
        secret.fill('\u0000')
    }

    override suspend fun authenticate(request: RequestMetadata): AuthenticationResult {
        val values = request.headerValues(headerName)
        if (values.isEmpty()) return AuthenticationResult.MissingCredentials
        if (values.size != 1 || values.single().isBlank()) return AuthenticationResult.InvalidCredentials

        val providedDigest = digest(values.single())
        return if (MessageDigest.isEqual(expectedDigest, providedDigest)) {
            AuthenticationResult.Authenticated(
                Identity(
                    subject = subject,
                    scopes = scopes,
                    claims = mapOf("authentication_method" to "api-key"),
                ),
            )
        } else {
            AuthenticationResult.InvalidCredentials
        }
    }

    private companion object {
        fun digest(value: String): ByteArray =
            MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    }
}
