package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.spi.HealthContributor
import io.github.ghostcode94.gateway.spi.HealthResult
import io.github.ghostcode94.gateway.spi.HealthStatus
import java.util.concurrent.CancellationException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlinx.coroutines.runBlocking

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
    fun `preserves coroutine cancellation`() {
        val registry = HealthRegistry(
            listOf(contributor("store") { throw CancellationException("shutdown") }),
        )

        assertFailsWith<CancellationException> { runBlocking { registry.readiness() } }
    }

    private fun contributor(id: String, check: suspend () -> HealthResult): HealthContributor =
        object : HealthContributor {
            override val id: String = id

            override suspend fun check(): HealthResult = check.invoke()
        }
}
