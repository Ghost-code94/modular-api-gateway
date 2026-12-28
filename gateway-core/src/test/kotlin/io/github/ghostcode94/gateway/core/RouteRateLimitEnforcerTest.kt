package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.RouteRateLimitPolicyConfig
import io.github.ghostcode94.gateway.config.RouteRateLimitSubject
import io.github.ghostcode94.gateway.config.RouteRateLimitUnavailableAction
import io.github.ghostcode94.gateway.spi.Identity
import io.github.ghostcode94.gateway.spi.RateLimitDecision
import io.github.ghostcode94.gateway.spi.RateLimitRequest
import io.github.ghostcode94.gateway.spi.RateLimiter
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

class RouteRateLimitEnforcerTest {
    @Test
    fun `uses trusted client address and returns provider rejection`() = runBlocking {
        var captured: RateLimitRequest? = null
        val limiter = RateLimiter { request ->
            captured = request
            RateLimitDecision.Rejected(17)
        }

        val outcome = enforceRouteRateLimits(
            policies = listOf(policy()),
            clientAddress = "203.0.113.8",
            identity = null,
            rateLimiters = mapOf("redis" to limiter),
        )

        assertEquals(RouteRateLimitOutcome.Rejected(17), outcome)
        assertEquals("203.0.113.8", captured?.key)
        assertEquals("login-ip", captured?.policyId)
    }

    @Test
    fun `identity subject is namespaced by tenant and issuer`() = runBlocking {
        var capturedKey: String? = null
        val limiter = RateLimiter { request ->
            capturedKey = request.key
            RateLimitDecision.Allowed()
        }

        val outcome = enforceRouteRateLimits(
            policies = listOf(policy(subject = RouteRateLimitSubject.IDENTITY_SUBJECT)),
            clientAddress = "203.0.113.8",
            identity = Identity(subject = "42", tenantId = "tenant", issuer = "issuer"),
            rateLimiters = mapOf("redis" to limiter),
        )

        assertEquals(RouteRateLimitOutcome.Allowed, outcome)
        assertEquals("tenant\u0000issuer\u000042", capturedKey)
    }

    @Test
    fun `unavailable policies have explicit fail behavior`() = runBlocking {
        val unavailable = RateLimiter { RateLimitDecision.Unavailable("timeout") }

        val allowed = enforceRouteRateLimits(
            policies = listOf(policy(onUnavailable = RouteRateLimitUnavailableAction.ALLOW)),
            clientAddress = "203.0.113.8",
            identity = null,
            rateLimiters = mapOf("redis" to unavailable),
        )
        val denied = enforceRouteRateLimits(
            policies = listOf(policy(onUnavailable = RouteRateLimitUnavailableAction.DENY)),
            clientAddress = "203.0.113.8",
            identity = null,
            rateLimiters = mapOf("redis" to unavailable),
        )

        assertEquals(RouteRateLimitOutcome.Allowed, allowed)
        assertEquals(RouteRateLimitOutcome.Unavailable, denied)
    }

    private fun policy(
        subject: RouteRateLimitSubject = RouteRateLimitSubject.CLIENT_ADDRESS,
        onUnavailable: RouteRateLimitUnavailableAction = RouteRateLimitUnavailableAction.DENY,
    ) = RouteRateLimitPolicyConfig(
        provider = "redis",
        policyId = "login-ip",
        subject = subject,
        limit = 5,
        windowSeconds = 10,
        onUnavailable = onUnavailable,
    )
}
