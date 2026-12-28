package io.github.ghostcode94.gateway.embedded.ktor16

import io.github.ghostcode94.gateway.core.BasicAuthPluginArtifactFetcher
import io.github.ghostcode94.gateway.spi.AuthenticationProviderFactory
import io.github.ghostcode94.gateway.spi.GatewayPluginProvider
import io.github.ghostcode94.gateway.spi.GatewaySpi
import io.github.ghostcode94.gateway.spi.PluginDescriptor
import io.github.ghostcode94.gateway.spi.SecretReference
import io.github.ghostcode94.gateway.spi.SecretResolver
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

class EmbeddedPluginAcquisitionTest {
    @Test
    fun `config file loading shares the host resolver with artifact acquisition and runtime`() {
        val root = createTempDirectory("embedded-plugin-acquisition")
        val pluginDirectory = Files.createDirectory(root.resolve("plugins"))
        val sourceJar = createPluginJar(root.resolve("source.jar"))
        val packagePassword = "package-token".toCharArray()
        val runtimeSecret = "runtime-api-key".toCharArray()
        val resolvedReferences = mutableListOf<String>()
        var receivedPassword: CharArray? = null
        val secretResolver = SecretResolver { reference ->
            resolvedReferences += reference.value
            when (reference.value) {
                PACKAGE_PASSWORD_REF -> packagePassword
                RUNTIME_SECRET_REF -> runtimeSecret
                else -> null
            }
        }
        val fetcher = object : BasicAuthPluginArtifactFetcher {
            override fun fetch(sourceUrl: URI, destination: Path, maxBytes: Long) {
                error("basic-auth overload must be used")
            }

            override fun fetch(
                sourceUrl: URI,
                destination: Path,
                maxBytes: Long,
                allowedRedirectHosts: Set<String>,
            ) {
                error("basic-auth overload must be used")
            }

            override fun fetch(
                sourceUrl: URI,
                destination: Path,
                maxBytes: Long,
                allowedRedirectHosts: Set<String>,
                username: String,
                password: CharArray,
            ) {
                assertEquals("Ghost-code94", username)
                assertEquals(setOf("github-registry-files.githubusercontent.com"), allowedRedirectHosts)
                receivedPassword = password
                Files.copy(sourceJar, destination, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        val configPath = root.resolve("gateway.yaml")
        Files.writeString(configPath, config(pluginDirectory, sha256(sourceJar)))

        val runtime = EmbeddedGatewayRuntime.fromConfigFile(
            path = configPath,
            secretResolver = secretResolver,
            parentFirstPackagePrefixes = emptyList(),
            childOnlyPackagePrefixes = emptyList(),
            artifactFetcher = fetcher,
        )
        try {
            assertEquals(listOf(PACKAGE_PASSWORD_REF, RUNTIME_SECRET_REF), resolvedReferences)
            assertSame(packagePassword, receivedPassword)
            assertTrue(packagePassword.all { it == '\u0000' })
        } finally {
            runtime.close()
        }
    }

    private fun config(pluginDirectory: Path, digest: String): String =
        """
        version: 1
        service:
          name: embedded-plugin-acquisition-test
        plugins:
          directory: ${pluginDirectory.toAbsolutePath()}
          artifacts:
            - id: embedded-acquisition-plugin
              file: embedded-acquisition-plugin.jar
              sha256: $digest
              sourceUrl: https://maven.pkg.github.com/example/plugin/plugin.jar
              allowedRedirectHosts: [github-registry-files.githubusercontent.com]
              basicAuth:
                username: Ghost-code94
                passwordRef: $PACKAGE_PASSWORD_REF
        auth:
          providers:
            runtime-key:
              type: api-key
              options:
                header: X-API-Key
                secretRef: $RUNTIME_SECRET_REF
        routes:
          - id: runtime-secret-route
            match:
              hosts: [api.example]
              pathPrefix: /
              methods: [GET]
            upstream:
              url: http://127.0.0.1:18080
            policies:
              auth: runtime-key
        """.trimIndent()

    private fun createPluginJar(path: Path): Path {
        val implementation = EmbeddedAcquisitionFixturePlugin::class.java.name
        val classEntry = implementation.replace('.', '/') + ".class"
        val classBytes = checkNotNull(
            EmbeddedAcquisitionFixturePlugin::class.java.classLoader.getResourceAsStream(classEntry),
        ).use { it.readBytes() }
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

    private companion object {
        const val PACKAGE_PASSWORD_REF = "test://package-token"
        const val RUNTIME_SECRET_REF = "test://runtime-key"
    }
}

class EmbeddedAcquisitionFixturePlugin : GatewayPluginProvider {
    override val descriptor = PluginDescriptor(
        id = "embedded-acquisition-plugin",
        version = "1.0.0",
        spiVersion = GatewaySpi.VERSION,
        providerTypes = emptySet(),
    )
    override val authenticationProviderFactories: Collection<AuthenticationProviderFactory> = emptyList()
}
