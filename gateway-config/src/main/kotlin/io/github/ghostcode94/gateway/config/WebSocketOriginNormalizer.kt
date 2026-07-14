package io.github.ghostcode94.gateway.config

import java.net.URI

object WebSocketOriginNormalizer {
    fun normalize(value: String): String? {
        if (
            value.isBlank() ||
            value != value.trim() ||
            value.any { it.isWhitespace() || Character.isISOControl(it) }
        ) {
            return null
        }
        val uri = runCatching { URI(value) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()?.takeIf { it == "http" || it == "https" } ?: return null
        if (
            uri.isOpaque ||
            uri.userInfo != null ||
            uri.rawQuery != null ||
            uri.rawFragment != null ||
            uri.rawPath.orEmpty().isNotEmpty()
        ) {
            return null
        }
        val authority = uri.rawAuthority?.let(HostNormalizer::parseAuthority) ?: return null
        val port = authority.port?.takeUnless {
            (scheme == "http" && it == 80) || (scheme == "https" && it == 443)
        }
        return buildString {
            append(scheme)
            append("://")
            append(authority.host)
            port?.let { append(':').append(it) }
        }
    }
}
