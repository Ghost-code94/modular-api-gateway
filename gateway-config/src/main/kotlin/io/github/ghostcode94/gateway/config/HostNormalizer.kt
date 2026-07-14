package io.github.ghostcode94.gateway.config

import java.net.IDN

data class NormalizedAuthority(
    val host: String,
    val port: Int? = null,
) {
    val value: String get() = if (port == null) host else "$host:$port"
}

object HostNormalizer {
    fun normalize(rawHost: String): String? = parseAuthority(rawHost)?.host

    fun parseAuthority(rawAuthority: String): NormalizedAuthority? {
        if (
            rawAuthority.isBlank() ||
            rawAuthority != rawAuthority.trim() ||
            rawAuthority.any { it.isWhitespace() || Character.isISOControl(it) } ||
            rawAuthority.any { it in "/@,[]" } ||
            rawAuthority.count { it == ':' } > 1
        ) {
            return null
        }

        val (rawHost, port) = if (':' in rawAuthority) {
            val host = rawAuthority.substringBefore(':')
            val rawPort = rawAuthority.substringAfter(':')
            if (rawPort.isEmpty() || rawPort.any { !it.isDigit() }) return null
            val parsedPort = rawPort.toIntOrNull()?.takeIf { it in 1..65_535 } ?: return null
            host to parsedPort
        } else {
            rawAuthority to null
        }
        val host = rawHost.lowercase().trimEnd('.').takeIf { it.isNotBlank() } ?: return null
        val normalized = runCatching { IDN.toASCII(host, IDN.USE_STD3_ASCII_RULES).lowercase() }
            .getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: return null
        return NormalizedAuthority(normalized, port)
    }
}
