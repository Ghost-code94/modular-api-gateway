package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.RouteRateLimitPolicyConfig
import io.github.ghostcode94.gateway.config.RouteRateLimitSubject
import io.github.ghostcode94.gateway.config.RouteRateLimitUnavailableAction
import io.github.ghostcode94.gateway.spi.Identity
import io.github.ghostcode94.gateway.spi.RateLimitDecision
import io.github.ghostcode94.gateway.spi.RateLimitRequest
import io.github.ghostcode94.gateway.spi.RateLimiter
import java.util.concurrent.CancellationException

sealed interface RouteRateLimitOutcome {
    data object Allowed : RouteRateLimitOutcome
    data class Rejected(val retryAfterSeconds: Long) : RouteRateLimitOutcome
    data object Unavailable : RouteRateLimitOutcome
}

suspend fun enforceRouteRateLimits(
    policies: List<RouteRateLimitPolicyConfig>,
    clientAddress: String,
    identity: Identity?,
    rateLimiters: Map<String, RateLimiter>,
): RouteRateLimitOutcome {
    policies.forEach { policy ->
        val limiter = rateLimiters[policy.provider]
            ?: error("Validated rate-limit provider '${policy.provider}' is not installed")
        val key = policy.subjectKey(clientAddress, identity)
        val decision = try {
            limiter.evaluate(
                RateLimitRequest(
                    policyId = policy.policyId,
                    key = key,
                    limit = policy.limit,
                    windowSeconds = policy.windowSeconds,
                ),
            )
        } catch (cause: CancellationException) {
            throw cause
        } catch (_: Exception) {
            RateLimitDecision.Unavailable("provider_exception")
        }

        when (decision) {
            is RateLimitDecision.Allowed -> Unit
            is RateLimitDecision.Rejected -> return RouteRateLimitOutcome.Rejected(
                retryAfterSeconds = decision.retryAfterSeconds.coerceAtLeast(1),
            )
            is RateLimitDecision.Unavailable -> {
                if (policy.onUnavailable == RouteRateLimitUnavailableAction.DENY) {
                    return RouteRateLimitOutcome.Unavailable
                }
            }
        }
    }
    return RouteRateLimitOutcome.Allowed
}

private fun RouteRateLimitPolicyConfig.subjectKey(clientAddress: String, identity: Identity?): String =
    when (subject) {
        RouteRateLimitSubject.CLIENT_ADDRESS -> clientAddress
        RouteRateLimitSubject.IDENTITY_SUBJECT -> requireNotNull(identity) {
            "Validated identity-subject rate-limit policy requires authentication"
        }.let { authenticated ->
            listOf(
                authenticated.tenantId.orEmpty(),
                authenticated.issuer.orEmpty(),
                authenticated.subject,
            ).joinToString("\u0000")
        }
    }
