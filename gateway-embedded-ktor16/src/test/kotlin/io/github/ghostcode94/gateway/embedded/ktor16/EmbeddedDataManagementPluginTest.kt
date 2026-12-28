package io.github.ghostcode94.gateway.embedded.ktor16

import io.github.ghostcode94.gateway.config.DataManagementConfig
import io.github.ghostcode94.gateway.config.GatewayConfig
import io.github.ghostcode94.gateway.config.ProviderConfig
import io.github.ghostcode94.gateway.config.ServiceConfig
import io.github.ghostcode94.gateway.spi.AuthenticationProviderFactory
import io.github.ghostcode94.gateway.spi.DataDeletePatternRequest
import io.github.ghostcode94.gateway.spi.DataDeleteRequest
import io.github.ghostcode94.gateway.spi.DataGetRequest
import io.github.ghostcode94.gateway.spi.DataGetResult
import io.github.ghostcode94.gateway.spi.DataManagementOperations
import io.github.ghostcode94.gateway.spi.DataManagementProviderBinding
import io.github.ghostcode94.gateway.spi.DataManagementProviderContext
import io.github.ghostcode94.gateway.spi.DataManagementProviderFactory
import io.github.ghostcode94.gateway.spi.DataMutationResult
import io.github.ghostcode94.gateway.spi.DataPutRequest
import io.github.ghostcode94.gateway.spi.GatewayPluginProvider
import io.github.ghostcode94.gateway.spi.GatewaySpi
import io.github.ghostcode94.gateway.spi.HealthContributor
import io.github.ghostcode94.gateway.spi.HealthResult
import io.github.ghostcode94.gateway.spi.HealthStatus
import io.github.ghostcode94.gateway.spi.PluginDescriptor
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertSame

class EmbeddedDataManagementPluginTest {
    @Test
    fun `configured data provider starts exposes health and closes in lifecycle order`() {
        val events = mutableListOf<String>()
        val plugin = TestDataPlugin(events)
        val runtime = EmbeddedGatewayRuntime.create(
            config = dataConfig(),
            pluginProviders = listOf(plugin),
        )

        try {
            assertEquals(listOf("validate", "start", "create:application-cache"), events)
            assertSame(plugin.operations, runtime.dataManagementOperations("application-cache"))
            assertSame(plugin.operations, runtime.dataManagementOperationsOrNull("application-cache"))
            assertNull(runtime.dataManagementOperationsOrNull("missing-cache"))
            assertFailsWith<IllegalArgumentException> {
                runtime.dataManagementOperations("missing-cache")
            }

            runBlocking {
                val put = plugin.operations.putBytes(
                    DataPutRequest(
                        key = "sample",
                        value = byteArrayOf(1, 2, 3),
                        ttlSeconds = 30,
                    ),
                )
                assertEquals(DataMutationResult.Applied(1L), put)

                val hit = plugin.operations.getBytes(DataGetRequest("sample")) as DataGetResult.Hit
                assertContentEquals(byteArrayOf(1, 2, 3), hit.value)

                val readiness = runtime.components.healthRegistry.readiness()
                assertEquals(HealthStatus.UP, readiness.status)
                assertEquals(
                    setOf("test-data-module", "test-data:application-cache"),
                    readiness.checks.keys,
                )
            }

            assertEquals(1, plugin.moduleHealthChecks.get())
            assertEquals(1, plugin.bindingHealthChecks.get())
        } finally {
            runtime.close()
            runtime.close()
        }

        assertEquals(
            listOf(
                "validate",
                "start",
                "create:application-cache",
                "binding-close:application-cache",
                "plugin-close",
            ),
            events,
        )
    }

    @Test
    fun `unconfigured data plugin remains inert until runtime closes it`() {
        val events = mutableListOf<String>()
        val plugin = TestDataPlugin(events)
        val runtime = EmbeddedGatewayRuntime.create(
            config = GatewayConfig(version = 1, service = ServiceConfig("embedded-data-inert-test")),
            pluginProviders = listOf(plugin),
        )

        try {
            assertEquals(emptyList(), events)
            assertNull(runtime.dataManagementOperationsOrNull("application-cache"))

            val readiness = runBlocking { runtime.components.healthRegistry.readiness() }
            assertEquals(HealthStatus.UP, readiness.status)
            assertEquals(emptySet(), readiness.checks.keys)
            assertEquals(0, plugin.moduleHealthChecks.get())
            assertEquals(0, plugin.bindingHealthChecks.get())
        } finally {
            runtime.close()
            runtime.close()
        }

        assertEquals(listOf("plugin-close"), events)
    }

    private fun dataConfig(): GatewayConfig = GatewayConfig(
        version = 1,
        service = ServiceConfig("embedded-data-test"),
        dataManagement = DataManagementConfig(
            providers = mapOf(
                "application-cache" to ProviderConfig(
                    type = TestDataPlugin.TYPE,
                    options = mapOf("mode" to "memory"),
                ),
            ),
        ),
    )

    private class TestDataPlugin(
        private val events: MutableList<String>,
    ) : GatewayPluginProvider {
        val operations = InMemoryDataOperations()
        val moduleHealthChecks = AtomicInteger()
        val bindingHealthChecks = AtomicInteger()

        override val descriptor = PluginDescriptor(
            id = "test-data-plugin",
            version = "1.0.0",
            spiVersion = GatewaySpi.VERSION,
            providerTypes = emptySet(),
            dataManagementProviderTypes = setOf(TYPE),
        )

        override val authenticationProviderFactories: Collection<AuthenticationProviderFactory> = emptyList()

        override val dataManagementProviderFactories: Collection<DataManagementProviderFactory> = listOf(
            object : DataManagementProviderFactory {
                override val type: String = TYPE

                override fun validate(options: Map<String, String>): List<String> {
                    events += "validate"
                    return if (options == mapOf("mode" to "memory")) {
                        emptyList()
                    } else {
                        listOf("requires only options.mode=memory")
                    }
                }

                override fun create(context: DataManagementProviderContext): DataManagementProviderBinding {
                    events += "create:${context.providerId}"
                    return DataManagementProviderBinding(
                        operations = operations,
                        healthContributors = listOf(
                            healthContributor("test-data:${context.providerId}") {
                                bindingHealthChecks.incrementAndGet()
                                HealthResult(HealthStatus.UP)
                            },
                        ),
                        closeable = AutoCloseable { events += "binding-close:${context.providerId}" },
                    )
                }
            },
        )

        override val healthContributors: Collection<HealthContributor> = listOf(
            healthContributor("test-data-module") {
                moduleHealthChecks.incrementAndGet()
                HealthResult(HealthStatus.UP)
            },
        )

        override fun start() {
            events += "start"
        }

        override fun close() {
            events += "plugin-close"
        }

        companion object {
            const val TYPE = "test-data"
        }
    }

    private class InMemoryDataOperations : DataManagementOperations {
        private val values = mutableMapOf<String, ByteArray>()

        override suspend fun getBytes(request: DataGetRequest): DataGetResult =
            values[request.key]?.copyOf()?.let(DataGetResult::Hit) ?: DataGetResult.Miss

        override suspend fun putBytes(request: DataPutRequest): DataMutationResult {
            values[request.key] = request.value.copyOf()
            return DataMutationResult.Applied(1L)
        }

        override suspend fun delete(request: DataDeleteRequest): DataMutationResult =
            DataMutationResult.Applied(if (values.remove(request.key) == null) 0L else 1L)

        override suspend fun deleteByPattern(request: DataDeletePatternRequest): DataMutationResult =
            DataMutationResult.Rejected("not_supported")
    }
}

private fun healthContributor(
    contributorId: String,
    check: suspend () -> HealthResult,
): HealthContributor = object : HealthContributor {
    override val id: String = contributorId

    override suspend fun check(): HealthResult = check()
}
