package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.spi.SecretReference
import io.github.ghostcode94.gateway.spi.SecretResolver

class EnvironmentSecretResolver(
    private val environment: Map<String, String> = System.getenv(),
) : SecretResolver {
    private val namePattern = Regex("^[A-Z_][A-Z0-9_]{0,127}$")

    override fun resolve(reference: SecretReference): CharArray? {
        val names = when {
            reference.value.startsWith(PREFIX) -> listOf(reference.value.removePrefix(PREFIX))
            reference.value.startsWith(FALLBACK_PREFIX) ->
                reference.value.removePrefix(FALLBACK_PREFIX).split(',')
            else -> return null
        }
        if (names.isEmpty() || names.size > MAX_FALLBACKS || names.any { !namePattern.matches(it) }) return null
        return names.firstNotNullOfOrNull { name ->
            environment[name]?.takeIf { it.isNotBlank() }?.toCharArray()
        }
    }

    companion object {
        const val PREFIX = "env://"
        const val FALLBACK_PREFIX = "env-fallback://"
        private const val MAX_FALLBACKS = 4
    }
}
