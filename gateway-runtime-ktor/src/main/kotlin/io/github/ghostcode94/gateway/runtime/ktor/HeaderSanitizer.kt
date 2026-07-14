package io.github.ghostcode94.gateway.runtime.ktor

import io.github.ghostcode94.gateway.config.GatewayManagedHeaders
import io.github.ghostcode94.gateway.spi.CredentialDisposition
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HttpHeaders

internal object HeaderSanitizer {
    fun requestBlockedHeaders(
        headers: Headers,
        disposition: CredentialDisposition,
        injectedHeaders: Set<String> = emptySet(),
    ): Set<String> = buildSet {
        addAll(GatewayManagedHeaders.hopByHop)
        addAll(GatewayManagedHeaders.requestOnly)
        addAll(headers.names().map(String::lowercase).filter { it.startsWith("x-forwarded-") })
        addAll(connectionNominatedHeaders(headers))
        addAll(disposition.stripHeaders.map(String::lowercase))
        addAll(injectedHeaders.map(String::lowercase))
    }

    fun stripCookies(values: List<String>, cookieNames: Set<String>): List<String> {
        if (cookieNames.isEmpty()) return values
        return values.mapNotNull { value ->
            value.split(';')
                .asSequence()
                .map(String::trim)
                .filter(String::isNotEmpty)
                .filterNot { segment -> segment.substringBefore('=').trim() in cookieNames }
                .joinToString("; ")
                .takeIf(String::isNotEmpty)
        }
    }

    fun responseBlockedHeaders(headers: Headers, configuredHeaders: Set<String>): Set<String> = buildSet {
        addAll(GatewayManagedHeaders.hopByHop)
        addAll(connectionNominatedHeaders(headers))
        addAll(configuredHeaders.map(String::lowercase))
        add("content-length")
        add("content-type")
        add("x-request-id")
    }

    fun connectionNominatedHeaders(headers: Headers): Set<String> =
        headers.getAll("Connection")
            .orEmpty()
            .flatMap { value -> value.split(',') }
            .map { it.trim().lowercase() }
            .filter { it.isNotEmpty() }
            .toSet()

    fun responseContentType(headers: Headers): ContentType? =
        headers[HttpHeaders.ContentType]
            ?.takeUnless { "content-type" in connectionNominatedHeaders(headers) }
            ?.let { runCatching { ContentType.parse(it) }.getOrNull() }

    fun responseContentLength(headers: Headers): Long? =
        headers[HttpHeaders.ContentLength]
            ?.takeUnless { "content-length" in connectionNominatedHeaders(headers) }
            ?.toLongOrNull()
            ?.takeIf { it >= 0 }
}
