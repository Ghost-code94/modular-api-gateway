package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.spi.SecretReference
import io.github.ghostcode94.gateway.spi.SecretResolver

class EnvironmentSecretResolver(
    private val environment: Map<String, String> = System.getenv(),
) : SecretResolver {
    private val namePattern = Regex("^[A-Z_][A-Z0-9_]{0,127}$")

    override fun resolve(reference: SecretReference): CharArray? {
        val name = reference.value.removePrefix(PREFIX)
        if (!reference.value.startsWith(PREFIX) || !namePattern.matches(name)) return null
        return environment[name]?.takeIf { it.isNotBlank() }?.toCharArray()
    }

    companion object {
        const val PREFIX = "env://"
    }
}
