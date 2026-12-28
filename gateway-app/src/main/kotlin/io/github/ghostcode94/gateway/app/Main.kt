package io.github.ghostcode94.gateway.app

import io.github.ghostcode94.gateway.config.ConfigurationException
import io.github.ghostcode94.gateway.config.GatewayConfigLoader
import io.github.ghostcode94.gateway.core.EnvironmentSecretResolver
import io.github.ghostcode94.gateway.core.GatewayPluginLoader
import io.github.ghostcode94.gateway.runtime.ktor.GatewayRuntime
import io.github.ghostcode94.gateway.runtime.ktor.installGateway
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import org.slf4j.LoggerFactory
import java.nio.file.Path
import kotlin.io.path.Path
import kotlin.system.exitProcess

fun main(args: Array<String>) {
    val log = LoggerFactory.getLogger("modular.gateway.bootstrap")
    val environment = System.getenv()
    val configPath = resolveConfigPath(args, environment)
    val secretResolver = EnvironmentSecretResolver(environment)

    val config = try {
        GatewayConfigLoader(environment).load(configPath)
    } catch (cause: ConfigurationException) {
        log.error(cause.message)
        exitProcess(2)
    } catch (cause: Exception) {
        log.error("Unable to load gateway configuration from {}", configPath, cause)
        exitProcess(2)
    }

    val loadedPlugins = try {
        GatewayPluginLoader.load(
            config = config.plugins,
            configDirectory = configPath.toAbsolutePath().normalize().parent ?: Path(".").toAbsolutePath(),
            secretResolver = secretResolver,
        )
    } catch (cause: ConfigurationException) {
        log.error(cause.message)
        exitProcess(2)
    }

    val runtime = try {
        GatewayRuntime.create(
            config = config,
            secretResolver = secretResolver,
            pluginProviders = loadedPlugins.providers,
        )
    } catch (cause: ConfigurationException) {
        loadedPlugins.close()
        log.error(cause.message)
        exitProcess(2)
    } catch (cause: Exception) {
        loadedPlugins.close()
        log.error("Unable to initialize gateway runtime", cause)
        exitProcess(2)
    }

    log.info(
        "Starting service={} environment={} host={} port={} routes={} plugins={}",
        config.service.name,
        config.service.environment,
        config.server.host,
        config.server.port,
        config.routes.size,
        loadedPlugins.providers.size,
    )

    try {
        embeddedServer(
            factory = Netty,
            configure = {
                enableHttp2 = false
                enableH2c = false
                connectors.add(
                    EngineConnectorBuilder().apply {
                        host = config.server.host
                        port = config.server.port
                    },
                )
                shutdownGracePeriod = config.server.shutdownGraceMillis
                shutdownTimeout = config.server.shutdownTimeoutMillis
            },
            module = { installGateway(runtime, NettyRequestOriginExtractor.INSTANCE) },
        ).start(wait = true)
    } finally {
        runtime.close()
        loadedPlugins.close()
    }
}

internal fun resolveConfigPath(args: Array<String>, environment: Map<String, String>): Path {
    val fromArgs = args.firstOrNull { it.startsWith("--config=") }
        ?.substringAfter('=')
        ?.takeIf { it.isNotBlank() }
        ?: args.firstOrNull { !it.startsWith('-') }?.takeIf { it.isNotBlank() }
    return Path(fromArgs ?: environment["GATEWAY_CONFIG"] ?: "config/gateway.yaml")
}
