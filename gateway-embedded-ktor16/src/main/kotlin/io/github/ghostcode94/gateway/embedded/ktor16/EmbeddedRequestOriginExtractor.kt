package io.github.ghostcode94.gateway.embedded.ktor16

import io.github.ghostcode94.gateway.config.HostNormalizer
import io.github.ghostcode94.gateway.config.NormalizedAuthority
import io.ktor.server.application.ApplicationCall
import io.ktor.http.HttpHeaders

data class EmbeddedTrustedRequestOrigin(
    val authority: NormalizedAuthority,
    val scheme: String,
) {
    init {
        require(scheme == "http" || scheme == "https") { "scheme must be http or https" }
    }
}

fun interface EmbeddedRequestOriginExtractor {
    fun extract(call: ApplicationCall): EmbeddedTrustedRequestOrigin?
}

object Http1EmbeddedRequestOriginExtractor : EmbeddedRequestOriginExtractor {
    override fun extract(call: ApplicationCall): EmbeddedTrustedRequestOrigin? {
        val version = runCatching { call.request.local.version }.getOrNull() ?: return null
        if (!version.startsWith("HTTP/1", ignoreCase = true)) return null
        val scheme = runCatching { call.request.local.scheme.lowercase() }
            .getOrNull()
            ?.takeIf { it == "http" || it == "https" }
            ?: return null
        val authority = call.request.headers.getAll(HttpHeaders.Host)
            .orEmpty()
            .singleOrNull()
            ?.let(HostNormalizer::parseAuthority)
            ?: return null
        return EmbeddedTrustedRequestOrigin(authority, scheme)
    }
}
