package io.github.ghostcode94.gateway.config

import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.core.StreamReadFeature
import com.fasterxml.jackson.databind.json.JsonMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import com.fasterxml.jackson.module.kotlin.KotlinFeature
import com.fasterxml.jackson.module.kotlin.kotlinModule
import java.nio.file.Files
import java.nio.file.Path

class GatewayConfigLoader(
    private val environment: Map<String, String> = System.getenv(),
) {
    private val mapper = JsonMapper.builder(YAMLFactory())
        .addModule(
            kotlinModule {
                enable(KotlinFeature.StrictNullChecks)
            },
        )
        .enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
        .enable(DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES)
        .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
        .build()

    fun load(path: Path): GatewayConfig {
        require(Files.isRegularFile(path)) { "Configuration file does not exist: $path" }
        val fromFile = Files.newBufferedReader(path).use { reader ->
            mapper.readValue(reader, GatewayConfig::class.java)
        }
        val withOverrides = fromFile.copy(
            service = fromFile.service.copy(
                environment = environment["GATEWAY_ENVIRONMENT"] ?: fromFile.service.environment,
            ),
            server = fromFile.server.copy(
                host = environment["GATEWAY_BIND_HOST"] ?: fromFile.server.host,
                port = environmentPort() ?: fromFile.server.port,
            ),
        )
        GatewayConfigValidator().validateBase(withOverrides)
        return withOverrides
    }

    private fun environmentPort(): Int? {
        val rawPort = environment["GATEWAY_PORT"] ?: return null
        return rawPort.toIntOrNull()
            ?: throw ConfigurationException(listOf("GATEWAY_PORT must be an integer"))
    }
}
