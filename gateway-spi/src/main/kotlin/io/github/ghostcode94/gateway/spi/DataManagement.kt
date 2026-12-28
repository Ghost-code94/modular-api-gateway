package io.github.ghostcode94.gateway.spi

data class DataGetRequest(
    val key: String,
) {
    override fun toString(): String = "DataGetRequest(key=[REDACTED])"
}

sealed interface DataGetResult {
    data class Hit(val value: ByteArray) : DataGetResult {
        override fun equals(other: Any?): Boolean =
            this === other || other is Hit && value.contentEquals(other.value)

        override fun hashCode(): Int = value.contentHashCode()

        override fun toString(): String = "DataGetResult.Hit([REDACTED])"
    }

    data object Miss : DataGetResult

    data class Unavailable(val reasonCode: String) : DataGetResult
}

data class DataPutRequest(
    val key: String,
    val value: ByteArray,
    val ttlSeconds: Long,
    val recordVersion: Boolean = false,
) {
    override fun equals(other: Any?): Boolean =
        this === other ||
            other is DataPutRequest &&
            key == other.key &&
            value.contentEquals(other.value) &&
            ttlSeconds == other.ttlSeconds &&
            recordVersion == other.recordVersion

    override fun hashCode(): Int {
        var result = key.hashCode()
        result = 31 * result + value.contentHashCode()
        result = 31 * result + ttlSeconds.hashCode()
        result = 31 * result + recordVersion.hashCode()
        return result
    }

    override fun toString(): String =
        "DataPutRequest(key=[REDACTED], value=[REDACTED], ttlSeconds=$ttlSeconds, recordVersion=$recordVersion)"
}

data class DataDeleteRequest(
    val key: String,
) {
    override fun toString(): String = "DataDeleteRequest(key=[REDACTED])"
}

data class DataDeletePatternRequest(
    val pattern: String,
    val scanBatchSize: Int = 1_000,
    val unlinkBatchSize: Int = 500,
) {
    override fun toString(): String =
        "DataDeletePatternRequest(pattern=[REDACTED], scanBatchSize=$scanBatchSize, unlinkBatchSize=$unlinkBatchSize)"
}

sealed interface DataMutationResult {
    data class Applied(val affected: Long? = null) : DataMutationResult
    data class Rejected(val reasonCode: String) : DataMutationResult
    data class Unavailable(val reasonCode: String) : DataMutationResult
}

interface DataManagementOperations {
    suspend fun getBytes(request: DataGetRequest): DataGetResult

    suspend fun putBytes(request: DataPutRequest): DataMutationResult

    suspend fun delete(request: DataDeleteRequest): DataMutationResult

    suspend fun deleteByPattern(request: DataDeletePatternRequest): DataMutationResult
}

interface DataManagementProviderFactory {
    val type: String

    /** Returns safe, value-free configuration errors. */
    fun validate(options: Map<String, String>): List<String>

    /** Called once at startup for each configured data-management provider using [type]. */
    fun create(context: DataManagementProviderContext): DataManagementProviderBinding
}

data class DataManagementProviderContext(
    val providerId: String,
    val options: Map<String, String>,
    val secretResolver: SecretResolver,
) {
    override fun toString(): String =
        "DataManagementProviderContext(providerId=$providerId, options=[REDACTED], secretResolver=[REDACTED])"
}

data class DataManagementProviderBinding(
    val operations: DataManagementOperations,
    val healthContributors: Collection<HealthContributor> = emptyList(),
    val closeable: AutoCloseable? = null,
)
