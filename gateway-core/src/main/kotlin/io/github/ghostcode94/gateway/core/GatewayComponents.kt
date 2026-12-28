package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.ConfigurationException
import io.github.ghostcode94.gateway.config.GatewayConfig
import io.github.ghostcode94.gateway.spi.AuthenticationProviderBinding
import io.github.ghostcode94.gateway.spi.AuthenticationProviderContext
import io.github.ghostcode94.gateway.spi.AuthenticationProviderFactory
import io.github.ghostcode94.gateway.spi.DataManagementOperations
import io.github.ghostcode94.gateway.spi.DataManagementProviderBinding
import io.github.ghostcode94.gateway.spi.DataManagementProviderContext
import io.github.ghostcode94.gateway.spi.DataManagementProviderFactory
import io.github.ghostcode94.gateway.spi.HealthContributor
import io.github.ghostcode94.gateway.spi.KeyManagementOperations
import io.github.ghostcode94.gateway.spi.KeyManagementProviderBinding
import io.github.ghostcode94.gateway.spi.KeyManagementProviderContext
import io.github.ghostcode94.gateway.spi.KeyManagementProviderFactory
import io.github.ghostcode94.gateway.spi.RateLimitProviderBinding
import io.github.ghostcode94.gateway.spi.RateLimitProviderContext
import io.github.ghostcode94.gateway.spi.RateLimitProviderFactory
import io.github.ghostcode94.gateway.spi.RateLimiter
import io.github.ghostcode94.gateway.spi.SecretReference
import io.github.ghostcode94.gateway.spi.SecretResolver
import io.github.ghostcode94.gateway.spi.SessionOperations
import java.util.logging.Logger

private val gatewayComponentStartupLogger = Logger.getLogger("modular.gateway.startup")

private inline fun <T> timedProviderBinding(
    category: String,
    providerId: String,
    providerType: String,
    operation: () -> T,
): T {
    val startedAt = System.nanoTime()
    return try {
        operation()
    } finally {
        gatewayComponentStartupLogger.info(
            "gateway.startup.provider category=$category providerId=$providerId providerType=$providerType " +
                "durationMs=${(System.nanoTime() - startedAt) / 1_000_000}"
        )
    }
}

class GatewayComponents private constructor(
    val authenticationProviders: Map<String, AuthenticationProviderBinding>,
    val sessionOperations: Map<String, SessionOperations>,
    val rateLimiters: Map<String, RateLimiter>,
    val keyManagementOperations: Map<String, KeyManagementOperations>,
    val dataManagementOperations: Map<String, DataManagementOperations>,
    val upstreamRequestHeaders: Map<String, Map<String, CharArray>>,
    val healthRegistry: HealthRegistry,
    private val closeables: List<AutoCloseable>,
    private val secretValues: List<CharArray>,
) : AutoCloseable {
    override fun close() {
        closeables.asReversed().forEach { closeable -> runCatching { closeable.close() } }
        secretValues.forEach { value -> value.fill('\u0000') }
    }

    companion object {
        fun fromConfig(
            config: GatewayConfig,
            secretResolver: SecretResolver,
            providerFactories: Collection<AuthenticationProviderFactory>,
            rateLimitProviderFactories: Collection<RateLimitProviderFactory> = emptyList(),
            keyManagementProviderFactories: Collection<KeyManagementProviderFactory> = emptyList(),
            dataManagementProviderFactories: Collection<DataManagementProviderFactory> = emptyList(),
            moduleHealthContributors: Collection<HealthContributor> = emptyList(),
            resolveUpstreamRequestHeaders: Boolean = true,
        ): GatewayComponents {
            val factories = providerFactories.associateBy { it.type }
            val rateLimitFactories = rateLimitProviderFactories.associateBy { it.type }
            val keyManagementFactories = keyManagementProviderFactories.associateBy { it.type }
            val dataManagementFactories = dataManagementProviderFactories.associateBy { it.type }
            val providers = linkedMapOf<String, AuthenticationProviderBinding>()
            val rateLimiters = linkedMapOf<String, RateLimitProviderBinding>()
            val keyManagement = linkedMapOf<String, KeyManagementProviderBinding>()
            val dataManagement = linkedMapOf<String, DataManagementProviderBinding>()
            val closeables = mutableListOf<AutoCloseable>()
            val secretValues = mutableListOf<CharArray>()
            val errors = mutableListOf<String>()
            val referencedProviderIds = config.routes
                .map { it.policies.auth }
                .filterNot { it == "anonymous" }
                .toSet()

            config.auth.providers.filterKeys { it in referencedProviderIds }.forEach { (id, provider) ->
                val factory = factories[provider.type] ?: return@forEach
                val binding = try {
                    timedProviderBinding("auth", id, provider.type) {
                        factory.create(
                            AuthenticationProviderContext(
                                providerId = id,
                                options = provider.options.toMap(),
                                secretResolver = secretResolver,
                            ),
                        )
                    }
                } catch (cause: ProviderStartupException) {
                    errors += "auth provider '$id' ${cause.message}"
                    return@forEach
                } catch (_: Exception) {
                    errors += "auth provider '$id' could not be created"
                    return@forEach
                }

                validateBinding(id, binding, errors)
                providers[id] = binding
                binding.closeable?.let(closeables::add)
            }

            config.rateLimit.providers.forEach { (id, provider) ->
                val factory = rateLimitFactories[provider.type] ?: return@forEach
                val binding = try {
                    timedProviderBinding("rate-limit", id, provider.type) {
                        factory.create(
                            RateLimitProviderContext(
                                providerId = id,
                                options = provider.options.toMap(),
                                secretResolver = secretResolver,
                            ),
                        )
                    }
                } catch (cause: ProviderStartupException) {
                    errors += "rate limit provider '$id' ${cause.message}"
                    return@forEach
                } catch (_: Exception) {
                    errors += "rate limit provider '$id' could not be created"
                    return@forEach
                }

                validateRateLimitBinding(id, binding, errors)
                rateLimiters[id] = binding
                binding.closeable?.let(closeables::add)
            }

            config.keyManagement.providers.forEach { (id, provider) ->
                val factory = keyManagementFactories[provider.type] ?: return@forEach
                val binding = try {
                    timedProviderBinding("key-management", id, provider.type) {
                        factory.create(
                            KeyManagementProviderContext(
                                providerId = id,
                                options = provider.options.toMap(),
                                secretResolver = secretResolver,
                            ),
                        )
                    }
                } catch (cause: ProviderStartupException) {
                    errors += "key-management provider '$id' ${cause.message}"
                    return@forEach
                } catch (_: Exception) {
                    errors += "key-management provider '$id' could not be created"
                    return@forEach
                }

                validateKeyManagementBinding(id, binding, errors)
                keyManagement[id] = binding
                binding.closeable?.let(closeables::add)
            }

            config.dataManagement.providers.forEach { (id, provider) ->
                val factory = dataManagementFactories[provider.type] ?: return@forEach
                val binding = try {
                    timedProviderBinding("data-management", id, provider.type) {
                        factory.create(
                            DataManagementProviderContext(
                                providerId = id,
                                options = provider.options.toMap(),
                                secretResolver = secretResolver,
                            ),
                        )
                    }
                } catch (cause: ProviderStartupException) {
                    errors += "data-management provider '$id' ${cause.message}"
                    return@forEach
                } catch (_: Exception) {
                    errors += "data-management provider '$id' could not be created"
                    return@forEach
                }

                validateDataManagementBinding(id, binding, errors)
                dataManagement[id] = binding
                binding.closeable?.let(closeables::add)
            }

            val healthContributors = moduleHealthContributors +
                providers.values.flatMap { it.healthContributors } +
                rateLimiters.values.flatMap { it.healthContributors } +
                keyManagement.values.flatMap { it.healthContributors } +
                dataManagement.values.flatMap { it.healthContributors }
            val healthReadinessImpacts = buildMap {
                config.auth.providers.forEach { (id, provider) ->
                    providers[id]?.healthContributors?.forEach { put(it.id, provider.readinessImpact) }
                }
                config.rateLimit.providers.forEach { (id, provider) ->
                    rateLimiters[id]?.healthContributors?.forEach { put(it.id, provider.readinessImpact) }
                }
                config.keyManagement.providers.forEach { (id, provider) ->
                    keyManagement[id]?.healthContributors?.forEach { put(it.id, provider.readinessImpact) }
                }
                config.dataManagement.providers.forEach { (id, provider) ->
                    dataManagement[id]?.healthContributors?.forEach { put(it.id, provider.readinessImpact) }
                }
            }
            val sessionOperations = providers
                .mapNotNull { (id, binding) -> binding.sessionOperations?.let { id to it } }
                .toMap()
            healthContributors
                .groupingBy { it.id }
                .eachCount()
                .filterValues { it > 1 }
                .keys
                .forEach { errors += "health contributor '$it' is registered more than once" }

            val upstreamRequestHeaders = if (resolveUpstreamRequestHeaders) {
                config.routes.associate { route ->
                    route.id to route.upstream.requestHeaders.mapNotNull { (name, reference) ->
                        val value = secretResolver.resolve(SecretReference(reference))
                        if (
                            value == null ||
                            value.all(Char::isWhitespace) ||
                            value.any { character -> character.code < 0x20 || character.code == 0x7f }
                        ) {
                            value?.fill('\u0000')
                            errors += "route '${route.id}' upstream request header '$name' could not resolve its configured secret"
                            null
                        } else {
                            secretValues += value
                            name to value
                        }
                    }.toMap()
                }
            } else {
                config.routes.associate { route -> route.id to emptyMap() }
            }

            if (errors.isNotEmpty()) {
                closeables.asReversed().forEach { closeable -> runCatching { closeable.close() } }
                secretValues.forEach { value -> value.fill('\u0000') }
                throw ConfigurationException(errors.distinct())
            }
            return GatewayComponents(
                authenticationProviders = providers.toMap(),
                sessionOperations = sessionOperations,
                rateLimiters = rateLimiters.mapValues { (_, binding) -> binding.limiter }.toMap(),
                keyManagementOperations = keyManagement.mapValues { (_, binding) -> binding.operations }.toMap(),
                dataManagementOperations = dataManagement.mapValues { (_, binding) -> binding.operations }.toMap(),
                upstreamRequestHeaders = upstreamRequestHeaders,
                healthRegistry = HealthRegistry(
                    contributors = healthContributors.toList(),
                    readinessImpacts = healthReadinessImpacts,
                ),
                closeables = closeables.toList(),
                secretValues = secretValues.toList(),
            )
        }

        private fun validateBinding(
            providerId: String,
            binding: AuthenticationProviderBinding,
            errors: MutableList<String>,
        ) {
            val challenge = binding.challenge
            if (challenge != null && (
                    challenge.isBlank() ||
                        challenge.any { it == '\r' || it == '\n' }
                    )
            ) {
                errors += "auth provider '$providerId' returned an invalid challenge"
            }
            binding.credentialDisposition.stripHeaders.forEach { header ->
                if (!HTTP_FIELD_NAME.matches(header)) {
                    errors += "auth provider '$providerId' returned invalid credential header metadata"
                }
            }
            binding.credentialDisposition.stripCookies.forEach { cookie ->
                if (!HTTP_FIELD_NAME.matches(cookie)) {
                    errors += "auth provider '$providerId' returned invalid credential cookie metadata"
                }
            }
            binding.healthContributors.forEach { contributor ->
                if (contributor.id.isBlank() || contributor.id.any { it == '\r' || it == '\n' }) {
                    errors += "auth provider '$providerId' returned an invalid health contributor id"
                }
            }
        }

        private fun validateRateLimitBinding(
            providerId: String,
            binding: RateLimitProviderBinding,
            errors: MutableList<String>,
        ) {
            binding.healthContributors.forEach { contributor ->
                if (contributor.id.isBlank() || contributor.id.any { it == '\r' || it == '\n' }) {
                    errors += "rate limit provider '$providerId' returned an invalid health contributor id"
                }
            }
        }

        private fun validateKeyManagementBinding(
            providerId: String,
            binding: KeyManagementProviderBinding,
            errors: MutableList<String>,
        ) {
            binding.healthContributors.forEach { contributor ->
                if (contributor.id.isBlank() || contributor.id.any { it == '\r' || it == '\n' }) {
                    errors += "key-management provider '$providerId' returned an invalid health contributor id"
                }
            }
        }

        private fun validateDataManagementBinding(
            providerId: String,
            binding: DataManagementProviderBinding,
            errors: MutableList<String>,
        ) {
            binding.healthContributors.forEach { contributor ->
                if (contributor.id.isBlank() || contributor.id.any { it == '\r' || it == '\n' }) {
                    errors += "data-management provider '$providerId' returned an invalid health contributor id"
                }
            }
        }

        private val HTTP_FIELD_NAME = Regex("^[!#\\x24%&'*+.^_`|~0-9A-Za-z-]+$")
    }
}
