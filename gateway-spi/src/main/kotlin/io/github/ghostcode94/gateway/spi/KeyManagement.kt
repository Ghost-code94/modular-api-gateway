package io.github.ghostcode94.gateway.spi

data class DataKeyRequest(
    val keyId: String,
) {
    override fun toString(): String = "DataKeyRequest(keyId=[REDACTED])"
}

sealed interface DataKeyResult {
    data class Available(val plaintext: ByteArray) : DataKeyResult {
        override fun equals(other: Any?): Boolean =
            this === other || other is Available && plaintext.contentEquals(other.plaintext)

        override fun hashCode(): Int = plaintext.contentHashCode()

        override fun toString(): String = "DataKeyResult.Available([REDACTED])"
    }

    data class Unavailable(val reasonCode: String) : DataKeyResult
}

fun interface KeyManagementOperations {
    suspend fun getPlainDataKey(request: DataKeyRequest): DataKeyResult
}

interface KeyManagementProviderFactory {
    val type: String

    /** Returns safe, value-free configuration errors. */
    fun validate(options: Map<String, String>): List<String>

    /** Called once at startup for each configured key-management provider using [type]. */
    fun create(context: KeyManagementProviderContext): KeyManagementProviderBinding
}

data class KeyManagementProviderContext(
    val providerId: String,
    val options: Map<String, String>,
    val secretResolver: SecretResolver,
) {
    override fun toString(): String =
        "KeyManagementProviderContext(providerId=$providerId, options=[REDACTED], secretResolver=[REDACTED])"
}

data class KeyManagementProviderBinding(
    val operations: KeyManagementOperations,
    val healthContributors: Collection<HealthContributor> = emptyList(),
    val closeable: AutoCloseable? = null,
)
