package io.github.ghostcode94.gateway.runtime.ktor

import io.github.ghostcode94.gateway.config.NormalizedAuthority
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall

data class TrustedRequestOrigin(
    val authority: NormalizedAuthority,
    val scheme: String,
) {
    init {
        require(scheme == "http" || scheme == "https") { "scheme must be http or https" }
    }
}

fun interface RequestOriginExtractor {
    fun extract(call: ApplicationCall): TrustedRequestOrigin?
}

/**
 * Engine-neutral extractor for HTTP/1. HTTP/2 adapters must read the raw
 * pseudoheaders and transport state from their engine rather than infer either one.
 */
object Http1RequestOriginExtractor : RequestOriginExtractor {
    override fun extract(call: ApplicationCall): TrustedRequestOrigin? {
        val version = runCatching { call.request.local.version }.getOrNull() ?: return null
        if (!version.startsWith("HTTP/1", ignoreCase = true)) return null
        val scheme = runCatching { call.request.local.scheme.lowercase() }
            .getOrNull()
            ?.takeIf { it == "http" || it == "https" }
            ?: return null
        val authority = RequestAuthorityResolver.resolve(
            call.request.headers.getAll(HttpHeaders.Host).orEmpty(),
        ) ?: return null
        return TrustedRequestOrigin(authority, scheme)
    }
}
