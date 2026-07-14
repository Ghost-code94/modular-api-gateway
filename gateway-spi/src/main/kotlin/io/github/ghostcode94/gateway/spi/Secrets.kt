package io.github.ghostcode94.gateway.spi

@JvmInline
value class SecretReference(val value: String) {
    override fun toString(): String = "SecretReference([REDACTED])"
}

fun interface SecretResolver {
    fun resolve(reference: SecretReference): CharArray?
}
