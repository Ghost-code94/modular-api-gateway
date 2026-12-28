package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.ProviderReadinessImpact
import io.github.ghostcode94.gateway.spi.HealthContributor
import io.github.ghostcode94.gateway.spi.HealthResult
import io.github.ghostcode94.gateway.spi.HealthStatus
import java.util.concurrent.CancellationException
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class HealthRegistryTest {
    @Test
    fun `maps contributor failure to down without leaking details`() = runBlocking {
        val registry = HealthRegistry(
            listOf(contributor("store") { error("private backend details") }),
        )

        val snapshot = registry.readiness()

        assertEquals(HealthStatus.DOWN, snapshot.status)
        assertEquals(HealthResult(HealthStatus.DOWN, "check_failed"), snapshot.checks["store"])
    }

    @Test
    fun `maps optional provider failures to degraded readiness`() = runBlocking {
        val registry = HealthRegistry(
            contributors = listOf(contributor("application-cache") { HealthResult(HealthStatus.DOWN, "unavailable") }),
            readinessImpacts = mapOf("application-cache" to ProviderReadinessImpact.DEGRADED),
        )

        val snapshot = registry.readiness()

        assertEquals(HealthStatus.DEGRADED, snapshot.status)
        assertEquals(
            HealthResult(HealthStatus.DEGRADED, "unavailable"),
            snapshot.checks["application-cache"],
        )
        assertEquals(true, snapshot.ready)
    }

    @Test
    fun `maps optional provider exceptions to degraded readiness`() = runBlocking {
        val registry = HealthRegistry(
            contributors = listOf(contributor("rate-limit") { error("private backend details") }),
            readinessImpacts = mapOf("rate-limit" to ProviderReadinessImpact.DEGRADED),
        )

        val snapshot = registry.readiness()

        assertEquals(HealthStatus.DEGRADED, snapshot.status)
        assertEquals(
            HealthResult(HealthStatus.DEGRADED, "check_failed"),
            snapshot.checks["rate-limit"],
        )
    }

    @Test
    fun `preserves coroutine cancellation`() {
        val registry = HealthRegistry(
            listOf(contributor("store") { throw CancellationException("shutdown") }),
        )

        assertFailsWith<CancellationException> { runBlocking { registry.readiness() } }
    }

    @Test
    fun `bounds a contributor that never completes`() = runBlocking {
        val registry = HealthRegistry(
            listOf(contributor("stalled-store") { awaitCancellation() }),
        )

        val snapshot = withTimeout(4_000) { registry.readiness() }

        assertEquals(HealthStatus.DOWN, snapshot.status)
        assertEquals(HealthResult(HealthStatus.DOWN, "check_timeout"), snapshot.checks["stalled-store"])
    }

    @Test
    fun `runs contributor checks concurrently while preserving registration order`() = runBlocking {
        val started = AtomicInteger()
        val bothStarted = CompletableDeferred<Unit>()
        suspend fun rendezvous(): HealthResult {
            if (started.incrementAndGet() == 2) bothStarted.complete(Unit)
            bothStarted.await()
            return HealthResult(HealthStatus.UP)
        }
        val registry = HealthRegistry(
            listOf(
                contributor("first") { rendezvous() },
                contributor("second") { rendezvous() },
            ),
        )

        val snapshot = withTimeout(1_000) { registry.readiness() }

        assertEquals(HealthStatus.UP, snapshot.status)
        assertEquals(listOf("first", "second"), snapshot.checks.keys.toList())
    }

    private fun contributor(id: String, check: suspend () -> HealthResult): HealthContributor =
        object : HealthContributor {
            override val id: String = id

            override suspend fun check(): HealthResult = check.invoke()
        }
}
