package io.github.ghostcode94.gateway.spi

object GatewaySpi {
    const val VERSION: Int = 5
}

data class PluginDescriptor(
    val id: String,
    val version: String,
    val spiVersion: Int,
    val providerTypes: Set<String>,
    val rateLimitProviderTypes: Set<String> = emptySet(),
    val keyManagementProviderTypes: Set<String> = emptySet(),
    val dataManagementProviderTypes: Set<String> = emptySet(),
)

/**
 * Service-provider entry point discovered from a configured, integrity-pinned plugin JAR.
 *
 * Implementations must be declared in
 * `META-INF/services/io.github.ghostcode94.gateway.spi.GatewayPluginProvider`.
 */
interface GatewayPluginProvider : AutoCloseable {
    val descriptor: PluginDescriptor

    val authenticationProviderFactories: Collection<AuthenticationProviderFactory>

    val rateLimitProviderFactories: Collection<RateLimitProviderFactory>
        get() = emptyList()

    val keyManagementProviderFactories: Collection<KeyManagementProviderFactory>
        get() = emptyList()

    val dataManagementProviderFactories: Collection<DataManagementProviderFactory>
        get() = emptyList()

    val healthContributors: Collection<HealthContributor>
        get() = emptyList()

    fun start() = Unit

    override fun close() = Unit
}

interface AuthenticationProviderFactory {
    val type: String

    /** Returns safe, value-free configuration errors. */
    fun validate(options: Map<String, String>): List<String>

    /** Called once at startup for each configured provider using [type]. */
    fun create(context: AuthenticationProviderContext): AuthenticationProviderBinding
}

data class AuthenticationProviderContext(
    val providerId: String,
    val options: Map<String, String>,
    val secretResolver: SecretResolver,
) {
    override fun toString(): String =
        "AuthenticationProviderContext(providerId=$providerId, options=[REDACTED], secretResolver=[REDACTED])"
}

data class AuthenticationProviderBinding(
    val authenticator: Authenticator,
    val challenge: String? = null,
    val credentialDisposition: CredentialDisposition = CredentialDisposition(),
    val healthContributors: Collection<HealthContributor> = emptyList(),
    val sessionOperations: SessionOperations? = null,
    val closeable: AutoCloseable? = null,
)

/** Credentials named here are removed before proxying unless a route opts into forwarding them. */
data class CredentialDisposition(
    val stripHeaders: Set<String> = emptySet(),
    val stripCookies: Set<String> = emptySet(),
)
