package io.github.ghostcode94.gateway.spi

enum class HealthStatus {
    UP,
    DEGRADED,
    DOWN,
}

data class HealthResult(
    val status: HealthStatus,
    val reasonCode: String? = null,
)

interface HealthContributor {
    val id: String

    suspend fun check(): HealthResult
}
