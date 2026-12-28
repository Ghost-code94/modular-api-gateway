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

interface RateLimitProviderFactory {
    val type: String

    /** Returns safe, value-free configuration errors. */
    fun validate(options: Map<String, String>): List<String>

    /** Called once at startup for each configured provider using [type]. */
    fun create(context: RateLimitProviderContext): RateLimitProviderBinding
}

data class RateLimitProviderContext(
    val providerId: String,
    val options: Map<String, String>,
    val secretResolver: SecretResolver,
) {
    override fun toString(): String =
        "RateLimitProviderContext(providerId=$providerId, options=[REDACTED], secretResolver=[REDACTED])"
}

data class RateLimitProviderBinding(
    val limiter: RateLimiter,
    val healthContributors: Collection<HealthContributor> = emptyList(),
    val closeable: AutoCloseable? = null,
)
