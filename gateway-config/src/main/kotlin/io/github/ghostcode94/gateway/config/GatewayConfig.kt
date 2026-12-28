package io.github.ghostcode94.gateway.config

import com.fasterxml.jackson.annotation.JsonProperty

data class GatewayConfig(
    val version: Int,
    val service: ServiceConfig,
    val plugins: PluginsConfig = PluginsConfig(),
    val server: ServerConfig = ServerConfig(),
    val management: ManagementConfig = ManagementConfig(),
    val security: SecurityConfig = SecurityConfig(),
    val auth: AuthConfig = AuthConfig(),
    val rateLimit: RateLimitConfig = RateLimitConfig(),
    val keyManagement: KeyManagementConfig = KeyManagementConfig(),
    val dataManagement: DataManagementConfig = DataManagementConfig(),
    val routes: List<RouteConfig> = emptyList(),
)

data class PluginsConfig(
    val directory: String = "plugins",
    val artifacts: List<PluginArtifactConfig> = emptyList(),
)

data class PluginArtifactConfig(
    val id: String,
    val file: String,
    val sha256: String,
    val sourceUrl: String? = null,
    val allowedRedirectHosts: Set<String> = emptySet(),
    val basicAuth: PluginArtifactBasicAuthConfig? = null,
)

data class PluginArtifactBasicAuthConfig(
    val username: String,
    val passwordRef: String,
)

data class ServiceConfig(
    val name: String,
    val environment: String = "local",
)

data class ServerConfig(
    val host: String = "0.0.0.0",
    val port: Int = 8080,
    val externalScheme: String? = null,
    val trustedProxyClientIpHeader: String? = null,
    val shutdownGraceMillis: Long = 5_000,
    val shutdownTimeoutMillis: Long = 15_000,
)

data class ManagementConfig(
    val livePath: String = "/live",
    val readyPath: String = "/ready",
    val hosts: Set<String> = setOf("localhost", "127.0.0.1"),
)

data class SecurityConfig(
    val maxRequestBodyBytes: Long = 1_048_576,
    val maxWebSocketFrameBytes: Long = 1_048_576,
    val webSocketFrameQueueCapacity: Int = 8,
    val responseHeaders: Map<String, String> = defaultSecurityHeaders(),
    val maxWebSocketConnectionMillis: Long = 300_000,
) {
    companion object {
        fun defaultSecurityHeaders(): Map<String, String> = mapOf(
            "X-Content-Type-Options" to "nosniff",
            "Referrer-Policy" to "no-referrer",
            "X-Frame-Options" to "DENY",
        )
    }
}

data class AuthConfig(
    val providers: Map<String, ProviderConfig> = emptyMap(),
)

data class RateLimitConfig(
    val providers: Map<String, ProviderConfig> = emptyMap(),
)

data class KeyManagementConfig(
    val providers: Map<String, ProviderConfig> = emptyMap(),
)

data class DataManagementConfig(
    val providers: Map<String, ProviderConfig> = emptyMap(),
)

data class ProviderConfig(
    val type: String,
    val options: Map<String, String> = emptyMap(),
    val readinessImpact: ProviderReadinessImpact = ProviderReadinessImpact.REQUIRED,
) {
    override fun toString(): String =
        "ProviderConfig(type=$type, readinessImpact=$readinessImpact, options=[REDACTED])"
}

enum class ProviderReadinessImpact {
    @JsonProperty("required")
    REQUIRED,

    @JsonProperty("degraded")
    DEGRADED,
}

data class RouteConfig(
    val id: String,
    val match: RouteMatchConfig,
    val upstream: UpstreamConfig,
    val policies: RoutePoliciesConfig,
)

data class RouteMatchConfig(
    val hosts: Set<String>,
    val pathPrefix: String,
    val methods: Set<String> = setOf("GET"),
)

data class UpstreamConfig(
    val url: String,
    val stripPrefix: Boolean = false,
    val connectTimeoutMillis: Long = 3_000,
    val requestTimeoutMillis: Long = 30_000,
    val requestHeaders: Map<String, String> = emptyMap(),
    val websocket: Boolean = false,
    val websocketOrigins: Set<String> = emptySet(),
)

data class RoutePoliciesConfig(
    val auth: String,
    val forwardCredential: Boolean = false,
    val rateLimits: List<RouteRateLimitPolicyConfig> = emptyList(),
)

data class RouteRateLimitPolicyConfig(
    val provider: String,
    val policyId: String,
    val subject: RouteRateLimitSubject = RouteRateLimitSubject.CLIENT_ADDRESS,
    val limit: Int,
    val windowSeconds: Long,
    val onUnavailable: RouteRateLimitUnavailableAction = RouteRateLimitUnavailableAction.DENY,
)

enum class RouteRateLimitSubject {
    @JsonProperty("client-address")
    CLIENT_ADDRESS,

    @JsonProperty("identity-subject")
    IDENTITY_SUBJECT,
}

enum class RouteRateLimitUnavailableAction {
    @JsonProperty("allow")
    ALLOW,

    @JsonProperty("deny")
    DENY,
}
