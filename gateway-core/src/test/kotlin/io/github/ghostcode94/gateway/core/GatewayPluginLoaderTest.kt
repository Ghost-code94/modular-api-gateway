package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.ConfigurationException
import io.github.ghostcode94.gateway.config.PluginArtifactConfig
import io.github.ghostcode94.gateway.config.PluginsConfig
import io.github.ghostcode94.gateway.spi.AuthenticationProviderFactory
import io.github.ghostcode94.gateway.spi.GatewayPluginProvider
import io.github.ghostcode94.gateway.spi.GatewaySpi
import io.github.ghostcode94.gateway.spi.PluginDescriptor
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GatewayPluginLoaderTest {
    @Test
    fun `downloads verifies installs and discovers a configured plugin`() {
        val sourceDirectory = createTempDirectory("gateway-plugin-source")
        val pluginDirectory = createTempDirectory("gateway-plugin-cache")
        val sourceJar = createPluginJar(sourceDirectory.resolve("source.jar"))
        val digest = sha256(sourceJar)
        var fetches = 0

        val config = PluginsConfig(
            directory = pluginDirectory.toString(),
            artifacts = listOf(
                PluginArtifactConfig(
                    id = "test-plugin",
                    file = "test-plugin.jar",
                    sha256 = digest,
                    sourceUrl = "https://plugins.example.test/test-plugin.jar",
                ),
            ),
        )
        val loaded = GatewayPluginLoader.load(config, pluginDirectory) { _, destination, maxBytes ->
            fetches++
            assertTrue(Files.size(sourceJar) < maxBytes)
            Files.copy(sourceJar, destination, StandardCopyOption.REPLACE_EXISTING)
        }

        try {
            assertEquals(1, fetches)
            assertEquals("test-plugin", loaded.providers.single().descriptor.id)
            assertTrue(Files.isRegularFile(pluginDirectory.resolve("test-plugin.jar")))
        } finally {
            loaded.providers.forEach { it.close() }
            loaded.close()
        }

        val cached = GatewayPluginLoader.load(config, pluginDirectory) { _, _, _ ->
            error("a verified cached artifact must not be downloaded again")
        }
        cached.providers.forEach { it.close() }
        cached.close()
    }

    @Test
    fun `never replaces a cached artifact whose digest does not match`() {
        val pluginDirectory = createTempDirectory("gateway-plugin-mismatch")
        val cachedJar = createPluginJar(pluginDirectory.resolve("test-plugin.jar"))
        var fetches = 0
        val config = PluginsConfig(
            directory = pluginDirectory.toString(),
            artifacts = listOf(
                PluginArtifactConfig(
                    id = "test-plugin",
                    file = cachedJar.fileName.toString(),
                    sha256 = "0".repeat(64),
                    sourceUrl = "https://plugins.example.test/replacement.jar",
                ),
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayPluginLoader.load(config, pluginDirectory) { _, _, _ -> fetches++ }
        }

        assertEquals(0, fetches)
        assertTrue(error.message.orEmpty().contains("failed SHA-256 verification"))
        assertTrue(Files.isRegularFile(cachedJar))
    }

    private fun createPluginJar(path: Path): Path {
        val implementation = FixtureGatewayPlugin::class.java.name
        val classEntry = implementation.replace('.', '/') + ".class"
        val classBytes = checkNotNull(FixtureGatewayPlugin::class.java.classLoader.getResourceAsStream(classEntry))
            .use { it.readBytes() }
        Files.newOutputStream(path).use { output ->
            JarOutputStream(output).use { jar ->
                jar.putNextEntry(JarEntry(classEntry))
                jar.write(classBytes)
                jar.closeEntry()
                jar.putNextEntry(
                    JarEntry("META-INF/services/io.github.ghostcode94.gateway.spi.GatewayPluginProvider"),
                )
                jar.write("$implementation\n".toByteArray())
                jar.closeEntry()
            }
        }
        return path
    }

    private fun sha256(path: Path): String = MessageDigest.getInstance("SHA-256")
        .digest(Files.readAllBytes(path))
        .joinToString("") { byte -> "%02x".format(byte) }
}

class FixtureGatewayPlugin : GatewayPluginProvider {
    override val descriptor: PluginDescriptor = PluginDescriptor(
        id = "test-plugin",
        version = "1.0.0",
        spiVersion = GatewaySpi.VERSION,
        providerTypes = emptySet(),
    )
    override val authenticationProviderFactories: Collection<AuthenticationProviderFactory> = emptyList()
}
