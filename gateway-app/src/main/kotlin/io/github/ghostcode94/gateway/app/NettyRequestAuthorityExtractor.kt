package io.github.ghostcode94.gateway.app

import io.github.ghostcode94.gateway.config.HostNormalizer
import io.github.ghostcode94.gateway.config.NormalizedAuthority
import io.github.ghostcode94.gateway.runtime.ktor.TrustedRequestOrigin

internal object NettyHttp2AuthorityResolver {
    fun resolve(
        rawAuthorities: List<String>,
        ordinaryHostHeaders: List<String>,
        schemes: List<String>,
        methods: List<String>,
        paths: List<String>,
        transportScheme: String,
    ): TrustedRequestOrigin? {
        val method = methods.singleOrNull()?.takeIf { it.isNotBlank() } ?: return null
        if (method.equals("CONNECT", ignoreCase = true)) return null
        paths.singleOrNull()?.takeIf { it.isNotBlank() } ?: return null
        val normalizedScheme = schemes.singleOrNull()
            ?.lowercase()
            ?.takeIf { it == "http" || it == "https" }
            ?: return null
        if (normalizedScheme != transportScheme) return null
        val authority = rawAuthorities.singleOrNull()?.let(HostNormalizer::parseAuthority) ?: return null
        if (ordinaryHostHeaders.isEmpty()) return TrustedRequestOrigin(authority, normalizedScheme)

        val ordinaryHost = ordinaryHostHeaders.singleOrNull()
            ?.let(HostNormalizer::parseAuthority)
            ?: return null
        val defaultPort = if (normalizedScheme == "https") 443 else 80
        val matchedAuthority = authority.takeIf {
            withoutDefaultPort(it, defaultPort) == withoutDefaultPort(ordinaryHost, defaultPort)
        } ?: return null
        return TrustedRequestOrigin(matchedAuthority, normalizedScheme)
    }

    private fun withoutDefaultPort(authority: NormalizedAuthority, defaultPort: Int): NormalizedAuthority =
        authority.copy(port = authority.port?.takeIf { it != defaultPort })
}
