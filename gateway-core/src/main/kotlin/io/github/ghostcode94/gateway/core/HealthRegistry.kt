package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.spi.HealthContributor
import io.github.ghostcode94.gateway.spi.HealthResult
import io.github.ghostcode94.gateway.spi.HealthStatus
import java.util.concurrent.CancellationException

data class HealthSnapshot(
    val status: HealthStatus,
    val checks: Map<String, HealthResult>,
) {
    val ready: Boolean get() = status != HealthStatus.DOWN
}

class HealthRegistry(
    private val contributors: List<HealthContributor>,
) {
    suspend fun readiness(): HealthSnapshot {
        val checks = contributors.associate { contributor ->
            val result = try {
                contributor.check()
            } catch (cause: CancellationException) {
                throw cause
            } catch (_: Exception) {
                HealthResult(HealthStatus.DOWN, "check_failed")
            }
            contributor.id to result
        }
        val status = when {
            checks.values.any { it.status == HealthStatus.DOWN } -> HealthStatus.DOWN
            checks.values.any { it.status == HealthStatus.DEGRADED } -> HealthStatus.DEGRADED
            else -> HealthStatus.UP
        }
        return HealthSnapshot(status, checks)
    }
}
