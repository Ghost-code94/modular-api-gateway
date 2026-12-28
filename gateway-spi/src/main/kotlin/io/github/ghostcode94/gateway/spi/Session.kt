package io.github.ghostcode94.gateway.spi

data class SessionIssueRequest(
    val identity: Identity,
    val cookieHeaders: List<String> = emptyList(),
) {
    override fun toString(): String = "SessionIssueRequest([REDACTED])"
}

sealed interface SessionIssueResult {
    data class Issued(val setCookieHeaders: List<String>) : SessionIssueResult
    data class Unavailable(val reasonCode: String) : SessionIssueResult
}

data class SessionClearRequest(
    val cookieHeaders: List<String> = emptyList(),
) {
    override fun toString(): String = "SessionClearRequest([REDACTED])"
}

sealed interface SessionClearResult {
    data class Cleared(val setCookieHeaders: List<String>) : SessionClearResult
    data class Missing(val setCookieHeaders: List<String>) : SessionClearResult
    data class InvalidCredential(val setCookieHeaders: List<String>) : SessionClearResult
    data class Unavailable(val reasonCode: String) : SessionClearResult
}

data class SessionSubjectReference(
    val issuer: String,
    val subject: String,
) {
    override fun toString(): String = "SessionSubjectReference([REDACTED])"
}

data class SessionSubjectRevocationRequest(
    val subject: SessionSubjectReference,
) {
    override fun toString(): String = "SessionSubjectRevocationRequest([REDACTED])"
}

sealed interface SessionSubjectRevocationResult {
    data object Revoked : SessionSubjectRevocationResult
    data class Unavailable(val reasonCode: String) : SessionSubjectRevocationResult
}

interface SessionOperations {
    suspend fun issue(request: SessionIssueRequest): SessionIssueResult

    suspend fun clear(request: SessionClearRequest): SessionClearResult

    suspend fun revokeSubject(request: SessionSubjectRevocationRequest): SessionSubjectRevocationResult

    fun expireCookies(): List<String>
}
