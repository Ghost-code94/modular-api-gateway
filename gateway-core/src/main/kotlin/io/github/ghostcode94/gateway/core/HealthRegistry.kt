package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.ProviderReadinessImpact
import io.github.ghostcode94.gateway.spi.HealthContributor
import io.github.ghostcode94.gateway.spi.HealthResult
import io.github.ghostcode94.gateway.spi.HealthStatus
import java.util.concurrent.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeoutOrNull

data class HealthSnapshot(
    val status: HealthStatus,
    val checks: Map<String, HealthResult>,
) {
    val ready: Boolean get() = status != HealthStatus.DOWN
}

class HealthRegistry(
    private val contributors: List<HealthContributor>,
    private val readinessImpacts: Map<String, ProviderReadinessImpact> = emptyMap(),
) {
    suspend fun readiness(): HealthSnapshot = coroutineScope {
        val checks = contributors
            .map { contributor ->
                async {
                    val result = try {
                        withTimeoutOrNull(CHECK_TIMEOUT_MILLIS) {
                            CompletedHealthCheck(contributor.check())
                        }?.result ?: HealthResult(HealthStatus.DOWN, "check_timeout")
                    } catch (cause: CancellationException) {
                        throw cause
                    } catch (_: Exception) {
                        HealthResult(HealthStatus.DOWN, "check_failed")
                    }
                    contributor.id to when {
                        result.status == HealthStatus.DOWN &&
                            readinessImpacts[contributor.id] == ProviderReadinessImpact.DEGRADED ->
                            result.copy(status = HealthStatus.DEGRADED)
                        else -> result
                    }
                }
            }
            .awaitAll()
            .associate { it }
        val status = when {
            checks.values.any { it.status == HealthStatus.DOWN } -> HealthStatus.DOWN
            checks.values.any { it.status == HealthStatus.DEGRADED } -> HealthStatus.DEGRADED
            else -> HealthStatus.UP
        }
        HealthSnapshot(status, checks)
    }

    private data class CompletedHealthCheck(val result: HealthResult)

    private companion object {
        const val CHECK_TIMEOUT_MILLIS = 3_000L
    }
}
