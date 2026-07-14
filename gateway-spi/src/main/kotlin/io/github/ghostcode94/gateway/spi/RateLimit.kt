package io.github.ghostcode94.gateway.spi

data class RateLimitRequest(
    val policyId: String,
    val key: String,
    val limit: Int,
    val windowSeconds: Long,
) {
    override fun toString(): String = "RateLimitRequest(policyId=$policyId, key=[REDACTED], limit=$limit, windowSeconds=$windowSeconds)"
}

sealed interface RateLimitDecision {
    data class Allowed(val remaining: Int? = null) : RateLimitDecision
    data class Rejected(val retryAfterSeconds: Long) : RateLimitDecision
    data class Unavailable(val reasonCode: String) : RateLimitDecision
}

fun interface RateLimiter {
    suspend fun evaluate(request: RateLimitRequest): RateLimitDecision
}
