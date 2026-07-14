package io.github.ghostcode94.gateway.runtime.ktor

import io.github.ghostcode94.gateway.config.HostNormalizer
import io.github.ghostcode94.gateway.config.NormalizedAuthority

internal object RequestAuthorityResolver {
    fun resolve(hostHeaders: List<String>): NormalizedAuthority? =
        hostHeaders.singleOrNull()?.let(HostNormalizer::parseAuthority)
}
