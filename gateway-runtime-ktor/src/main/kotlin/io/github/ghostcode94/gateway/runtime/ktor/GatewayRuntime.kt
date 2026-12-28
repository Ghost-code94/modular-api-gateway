package io.github.ghostcode94.gateway.runtime.ktor

import io.github.ghostcode94.gateway.config.GatewayConfig
import io.github.ghostcode94.gateway.config.GatewayConfigValidator
import io.github.ghostcode94.gateway.config.AuthConfig
import io.github.ghostcode94.gateway.config.DataManagementConfig
import io.github.ghostcode94.gateway.config.KeyManagementConfig
import io.github.ghostcode94.gateway.config.ManagementConfig
import io.github.ghostcode94.gateway.config.PluginsConfig
import io.github.ghostcode94.gateway.config.RateLimitConfig
import io.github.ghostcode94.gateway.config.RouteMatchConfig
import io.github.ghostcode94.gateway.config.SecurityConfig
import io.github.ghostcode94.gateway.core.ApiKeyAuthenticationProviderFactory
import io.github.ghostcode94.gateway.core.EnvironmentSecretResolver
import io.github.ghostcode94.gateway.core.GatewayComponents
import io.github.ghostcode94.gateway.core.RouteTable
import io.github.ghostcode94.gateway.spi.GatewayPluginProvider
import io.github.ghostcode94.gateway.spi.GatewaySpi
import io.github.ghostcode94.gateway.spi.SecretResolver
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.websocket.ChannelOverflow
import java.util.concurrent.atomic.AtomicBoolean

class GatewayRuntime private constructor(
    internal val config: GatewayConfig,
    internal val routeTable: RouteTable,
    internal val components: GatewayComponents,
    internal val httpClient: HttpClient,
    private val ownsHttpClient: Boolean,
    private val pluginProviders: List<GatewayPluginProvider>,
) : AutoCloseable {
    private val closed = AtomicBoolean()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        if (ownsHttpClient) httpClient.close()
        components.close()
        pluginProviders.asReversed().forEach { provider -> runCatching { provider.close() } }
    }

    companion object {
        fun create(
            config: GatewayConfig,
            secretResolver: SecretResolver = EnvironmentSecretResolver(),
            httpClient: HttpClient? = null,
            pluginProviders: Collection<GatewayPluginProvider> = emptyList(),
        ): GatewayRuntime {
            val snapshot = config.snapshot()
            val plugins = pluginProviders.toList()
            var components: GatewayComponents? = null
            var allocatedHttpClient: HttpClient? = null
            try {
                validatePluginProviders(plugins)
                val factories = listOf(ApiKeyAuthenticationProviderFactory()) +
                    plugins.flatMap { it.authenticationProviderFactories }
                val rateLimitFactories = plugins.flatMap { it.rateLimitProviderFactories }
                val keyManagementFactories = plugins.flatMap { it.keyManagementProviderFactories }
                val dataManagementFactories = plugins.flatMap { it.dataManagementProviderFactories }
                GatewayConfigValidator().validate(
                    snapshot,
                    factories,
                    rateLimitFactories,
                    keyManagementFactories,
                    dataManagementFactories,
                )
                val referencedProviderTypes = snapshot.routes
                    .map { it.policies.auth }
                    .filterNot { it == "anonymous" }
                    .mapNotNull { snapshot.auth.providers[it]?.type }
                    .toSet()
                val referencedRateLimitTypes = snapshot.rateLimit.providers.values
                    .map { it.type }
                    .toSet()
                val referencedKeyManagementTypes = snapshot.keyManagement.providers.values
                    .map { it.type }
                    .toSet()
                val referencedDataManagementTypes = snapshot.dataManagement.providers.values
                    .map { it.type }
                    .toSet()
                val activePlugins = plugins.filter { plugin ->
                    plugin.authenticationProviderFactories.any { it.type in referencedProviderTypes } ||
                        plugin.rateLimitProviderFactories.any { it.type in referencedRateLimitTypes } ||
                        plugin.keyManagementProviderFactories.any { it.type in referencedKeyManagementTypes } ||
                        plugin.dataManagementProviderFactories.any { it.type in referencedDataManagementTypes }
                }
                activePlugins.forEach(GatewayPluginProvider::start)
                val createdComponents = GatewayComponents.fromConfig(
                    config = snapshot,
                    secretResolver = secretResolver,
                    providerFactories = factories,
                    rateLimitProviderFactories = rateLimitFactories,
                    keyManagementProviderFactories = keyManagementFactories,
                    dataManagementProviderFactories = dataManagementFactories,
                    moduleHealthContributors = activePlugins.flatMap { it.healthContributors },
                )
                components = createdComponents
                val routeTable = RouteTable(snapshot)
                val transport = httpClient ?: HttpClient(CIO) {
                    expectSuccess = false
                    followRedirects = false
                    install(HttpTimeout)
                    install(WebSockets) {
                        pingIntervalMillis = 30_000
                        maxFrameSize = snapshot.security.maxWebSocketFrameBytes
                        channels {
                            incoming = bounded(
                                snapshot.security.webSocketFrameQueueCapacity,
                                ChannelOverflow.SUSPEND,
                            )
                            outgoing = bounded(
                                snapshot.security.webSocketFrameQueueCapacity,
                                ChannelOverflow.SUSPEND,
                            )
                        }
                    }
                }
                allocatedHttpClient = transport
                return GatewayRuntime(
                    config = snapshot,
                    routeTable = routeTable,
                    components = createdComponents,
                    httpClient = transport,
                    ownsHttpClient = httpClient == null,
                    pluginProviders = plugins,
                )
            } catch (cause: Throwable) {
                if (httpClient == null) allocatedHttpClient?.close()
                components?.close()
                plugins.asReversed().forEach { provider -> runCatching { provider.close() } }
                throw cause
            }
        }

        private fun validatePluginProviders(providers: List<GatewayPluginProvider>) {
            val errors = mutableListOf<String>()
            providers.groupingBy { it.descriptor.id }.eachCount().filterValues { it > 1 }.keys.forEach {
                errors += "plugin id '$it' is registered more than once"
            }
            providers.forEach { provider ->
                val descriptor = provider.descriptor
                if (descriptor.spiVersion != GatewaySpi.VERSION) {
                    errors += "plugin '${descriptor.id}' requires unsupported gateway SPI version ${descriptor.spiVersion}"
                }
                val types = provider.authenticationProviderFactories.map { it.type }
                if (types.toSet() != descriptor.providerTypes) {
                    errors += "plugin '${descriptor.id}' descriptor providerTypes do not match its factories"
                }
                val rateLimitTypes = provider.rateLimitProviderFactories.map { it.type }
                if (rateLimitTypes.toSet() != descriptor.rateLimitProviderTypes) {
                    errors += "plugin '${descriptor.id}' descriptor rateLimitProviderTypes do not match its factories"
                }
                val keyManagementTypes = provider.keyManagementProviderFactories.map { it.type }
                if (keyManagementTypes.toSet() != descriptor.keyManagementProviderTypes) {
                    errors += "plugin '${descriptor.id}' descriptor keyManagementProviderTypes do not match its factories"
                }
                val dataManagementTypes = provider.dataManagementProviderFactories.map { it.type }
                if (dataManagementTypes.toSet() != descriptor.dataManagementProviderTypes) {
                    errors += "plugin '${descriptor.id}' descriptor dataManagementProviderTypes do not match its factories"
                }
            }
            if (errors.isNotEmpty()) {
                throw io.github.ghostcode94.gateway.config.ConfigurationException(errors.distinct())
            }
        }
    }
}

private fun GatewayConfig.snapshot(): GatewayConfig = copy(
    plugins = PluginsConfig(
        directory = plugins.directory,
        artifacts = plugins.artifacts.map { artifact ->
            artifact.copy(
                allowedRedirectHosts = artifact.allowedRedirectHosts.toSet(),
                basicAuth = artifact.basicAuth?.copy(),
            )
        }.toList(),
    ),
    management = ManagementConfig(
        livePath = management.livePath,
        readyPath = management.readyPath,
        hosts = management.hosts.toSet(),
    ),
    security = SecurityConfig(
        maxRequestBodyBytes = security.maxRequestBodyBytes,
        maxWebSocketFrameBytes = security.maxWebSocketFrameBytes,
        webSocketFrameQueueCapacity = security.webSocketFrameQueueCapacity,
        responseHeaders = security.responseHeaders.toMap(),
        maxWebSocketConnectionMillis = security.maxWebSocketConnectionMillis,
    ),
    auth = AuthConfig(
        providers = auth.providers.mapValues { (_, provider) ->
            provider.copy(options = provider.options.toMap())
        }.toMap(),
    ),
    rateLimit = RateLimitConfig(
        providers = rateLimit.providers.mapValues { (_, provider) ->
            provider.copy(options = provider.options.toMap())
        }.toMap(),
    ),
    keyManagement = KeyManagementConfig(
        providers = keyManagement.providers.mapValues { (_, provider) ->
            provider.copy(options = provider.options.toMap())
        }.toMap(),
    ),
    dataManagement = DataManagementConfig(
        providers = dataManagement.providers.mapValues { (_, provider) ->
            provider.copy(options = provider.options.toMap())
        }.toMap(),
    ),
    routes = routes.map { route ->
        route.copy(
            match = RouteMatchConfig(
                hosts = route.match.hosts.toSet(),
                pathPrefix = route.match.pathPrefix,
                methods = route.match.methods.toSet(),
            ),
            upstream = route.upstream.copy(
                websocketOrigins = route.upstream.websocketOrigins.toSet(),
                requestHeaders = route.upstream.requestHeaders.toMap(),
            ),
            policies = route.policies.copy(rateLimits = route.policies.rateLimits.toList()),
        )
    }.toList(),
)
