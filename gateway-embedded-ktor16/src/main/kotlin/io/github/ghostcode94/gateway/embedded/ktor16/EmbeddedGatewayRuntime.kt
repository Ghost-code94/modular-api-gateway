package io.github.ghostcode94.gateway.embedded.ktor16

import io.github.ghostcode94.gateway.config.AuthConfig
import io.github.ghostcode94.gateway.config.ConfigurationException
import io.github.ghostcode94.gateway.config.DataManagementConfig
import io.github.ghostcode94.gateway.config.GatewayConfig
import io.github.ghostcode94.gateway.config.GatewayConfigLoader
import io.github.ghostcode94.gateway.config.GatewayConfigValidator
import io.github.ghostcode94.gateway.config.KeyManagementConfig
import io.github.ghostcode94.gateway.config.ManagementConfig
import io.github.ghostcode94.gateway.config.PluginsConfig
import io.github.ghostcode94.gateway.config.RateLimitConfig
import io.github.ghostcode94.gateway.config.RouteMatchConfig
import io.github.ghostcode94.gateway.config.SecurityConfig
import io.github.ghostcode94.gateway.core.ApiKeyAuthenticationProviderFactory
import io.github.ghostcode94.gateway.core.EnvironmentSecretResolver
import io.github.ghostcode94.gateway.core.GatewayComponents
import io.github.ghostcode94.gateway.core.GatewayPluginLoader
import io.github.ghostcode94.gateway.core.HttpsPluginArtifactFetcher
import io.github.ghostcode94.gateway.core.LoadedGatewayPlugins
import io.github.ghostcode94.gateway.core.PluginArtifactFetcher
import io.github.ghostcode94.gateway.core.RouteTable
import io.github.ghostcode94.gateway.spi.DataManagementOperations
import io.github.ghostcode94.gateway.spi.GatewayPluginProvider
import io.github.ghostcode94.gateway.spi.GatewaySpi
import io.github.ghostcode94.gateway.spi.KeyManagementOperations
import io.github.ghostcode94.gateway.spi.RateLimiter
import io.github.ghostcode94.gateway.spi.SecretResolver
import io.github.ghostcode94.gateway.spi.SessionOperations
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

private val embeddedGatewayStartupLogger = Logger.getLogger("modular.gateway.startup")

private inline fun <T> timedGatewayStartupStep(name: String, operation: () -> T): T {
    val startedAt = System.nanoTime()
    return try {
        operation()
    } finally {
        embeddedGatewayStartupLogger.info(
            "gateway.startup.step name=$name durationMs=${(System.nanoTime() - startedAt) / 1_000_000}"
        )
    }
}

class EmbeddedGatewayRuntime private constructor(
    internal val config: GatewayConfig,
    internal val routeTable: RouteTable,
    internal val components: GatewayComponents,
    private val pluginProviders: List<GatewayPluginProvider>,
    private val loadedPlugins: LoadedGatewayPlugins?,
) : AutoCloseable {
    private val closed = AtomicBoolean()

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        components.close()
        pluginProviders.asReversed().forEach { provider -> runCatching { provider.close() } }
        loadedPlugins?.close()
    }

    fun sessionOperations(providerId: String): SessionOperations =
        components.sessionOperations[providerId]
            ?: throw IllegalArgumentException("session operations '$providerId' are not configured")

    fun sessionOperationsOrNull(providerId: String): SessionOperations? =
        components.sessionOperations[providerId]

    fun rateLimiter(providerId: String): RateLimiter =
        components.rateLimiters[providerId]
            ?: throw IllegalArgumentException("rate limit provider '$providerId' is not configured")

    fun rateLimiterOrNull(providerId: String): RateLimiter? =
        components.rateLimiters[providerId]

    fun keyManagementOperations(providerId: String): KeyManagementOperations =
        components.keyManagementOperations[providerId]
            ?: throw IllegalArgumentException("key-management provider '$providerId' is not configured")

    fun keyManagementOperationsOrNull(providerId: String): KeyManagementOperations? =
        components.keyManagementOperations[providerId]

    fun dataManagementOperations(providerId: String): DataManagementOperations =
        components.dataManagementOperations[providerId]
            ?: throw IllegalArgumentException("data-management provider '$providerId' is not configured")

    fun dataManagementOperationsOrNull(providerId: String): DataManagementOperations? =
        components.dataManagementOperations[providerId]

    fun authenticationProviderOptions(providerId: String): Map<String, String>? =
        config.auth.providers[providerId]?.options?.toMap()

    companion object {
        fun fromConfigFile(
            path: Path,
            secretResolver: SecretResolver = EnvironmentSecretResolver(),
            parentFirstPackagePrefixes: Collection<String> = emptyList(),
            childOnlyPackagePrefixes: Collection<String> = emptyList(),
        ): EmbeddedGatewayRuntime = fromConfigFile(
            path = path,
            secretResolver = secretResolver,
            parentFirstPackagePrefixes = parentFirstPackagePrefixes,
            childOnlyPackagePrefixes = childOnlyPackagePrefixes,
            artifactFetcher = HttpsPluginArtifactFetcher,
        )

        fun fromConfigFile(
            path: Path,
            secretResolver: SecretResolver,
            parentFirstPackagePrefixes: Collection<String>,
            childOnlyPackagePrefixes: Collection<String>,
            artifactFetcher: PluginArtifactFetcher,
        ): EmbeddedGatewayRuntime {
            val config = timedGatewayStartupStep("config-load") {
                GatewayConfigLoader().load(path)
            }
            val loaded = timedGatewayStartupStep("plugin-load") {
                GatewayPluginLoader.load(
                    config = config.plugins,
                    configDirectory = path.toAbsolutePath().parent,
                    secretResolver = secretResolver,
                    parentFirstPackagePrefixes = parentFirstPackagePrefixes,
                    childOnlyPackagePrefixes = childOnlyPackagePrefixes,
                    artifactFetcher = artifactFetcher,
                )
            }
            return try {
                timedGatewayStartupStep("runtime-create") {
                    create(config, secretResolver, loaded.providers, loaded)
                }
            } catch (cause: Throwable) {
                loaded.close()
                throw cause
            }
        }

        fun create(
            config: GatewayConfig,
            secretResolver: SecretResolver = EnvironmentSecretResolver(),
            pluginProviders: Collection<GatewayPluginProvider> = emptyList(),
        ): EmbeddedGatewayRuntime = create(config, secretResolver, pluginProviders, null)

        private fun create(
            config: GatewayConfig,
            secretResolver: SecretResolver,
            pluginProviders: Collection<GatewayPluginProvider>,
            loadedPlugins: LoadedGatewayPlugins?,
        ): EmbeddedGatewayRuntime {
            val snapshot = config.snapshot()
            val plugins = pluginProviders.toList()
            var components: GatewayComponents? = null
            try {
                validatePluginProviders(plugins)
                val factories = listOf(ApiKeyAuthenticationProviderFactory()) +
                    plugins.flatMap { it.authenticationProviderFactories }
                val rateLimitFactories = plugins.flatMap { it.rateLimitProviderFactories }
                val keyManagementFactories = plugins.flatMap { it.keyManagementProviderFactories }
                val dataManagementFactories = plugins.flatMap { it.dataManagementProviderFactories }
                timedGatewayStartupStep("config-validate") {
                    GatewayConfigValidator().validate(
                        snapshot,
                        factories,
                        rateLimitFactories,
                        keyManagementFactories,
                        dataManagementFactories,
                    )
                }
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
                timedGatewayStartupStep("plugin-start") {
                    activePlugins.forEach(GatewayPluginProvider::start)
                }
                val createdComponents = timedGatewayStartupStep("provider-bindings") {
                    GatewayComponents.fromConfig(
                        config = snapshot,
                        secretResolver = secretResolver,
                        providerFactories = factories,
                        rateLimitProviderFactories = rateLimitFactories,
                        keyManagementProviderFactories = keyManagementFactories,
                        dataManagementProviderFactories = dataManagementFactories,
                        moduleHealthContributors = activePlugins.flatMap { it.healthContributors },
                        resolveUpstreamRequestHeaders = false,
                    )
                }
                components = createdComponents
                return EmbeddedGatewayRuntime(
                    config = snapshot,
                    routeTable = RouteTable(snapshot),
                    components = createdComponents,
                    pluginProviders = plugins,
                    loadedPlugins = loadedPlugins,
                )
            } catch (cause: Throwable) {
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
            if (errors.isNotEmpty()) throw ConfigurationException(errors.distinct())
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
