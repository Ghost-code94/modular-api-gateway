package io.github.ghostcode94.gateway.spi

data class RequestMetadata(
    val method: String,
    val host: String,
    val path: String,
    val headers: Map<String, List<String>>,
    val clientAddress: String? = null,
) {
    fun headerValues(name: String): List<String> =
        headers.entries
            .asSequence()
            .filter { it.key.equals(name, ignoreCase = true) }
            .flatMap { it.value.asSequence() }
            .toList()

    fun firstHeader(name: String): String? =
        headerValues(name).firstOrNull()

    override fun toString(): String = "RequestMetadata([REDACTED])"
}

data class Identity(
    val subject: String,
    val tenantId: String? = null,
    val issuer: String? = null,
    val scopes: Set<String> = emptySet(),
    val claims: Map<String, String> = emptyMap(),
) {
    override fun toString(): String = "Identity([REDACTED])"
}

sealed interface AuthenticationResult {
    data class Authenticated(val identity: Identity) : AuthenticationResult
    data object MissingCredentials : AuthenticationResult
    data object InvalidCredentials : AuthenticationResult
    data class Forbidden(val reasonCode: String) : AuthenticationResult
    data class Unavailable(val reasonCode: String) : AuthenticationResult
}

fun interface Authenticator {
    suspend fun authenticate(request: RequestMetadata): AuthenticationResult
}

data class AuthorizationRequest(
    val routeId: String,
    val request: RequestMetadata,
    val identity: Identity,
)

sealed interface AuthorizationDecision {
    data object Allow : AuthorizationDecision
    data class Deny(val reasonCode: String) : AuthorizationDecision
}

fun interface AuthorizationPolicy {
    suspend fun authorize(request: AuthorizationRequest): AuthorizationDecision
}
