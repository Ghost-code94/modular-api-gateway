package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.ConfigurationException
import io.github.ghostcode94.gateway.config.PluginArtifactBasicAuthConfig
import io.github.ghostcode94.gateway.config.PluginArtifactConfig
import io.github.ghostcode94.gateway.config.PluginsConfig
import io.github.ghostcode94.gateway.spi.AuthenticationProviderFactory
import io.github.ghostcode94.gateway.spi.GatewayPluginProvider
import io.github.ghostcode94.gateway.spi.GatewaySpi
import io.github.ghostcode94.gateway.spi.PluginDescriptor
import io.github.ghostcode94.gateway.spi.SecretResolver
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.net.URI
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.jar.JarEntry
import java.util.jar.JarOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertSame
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

    @Test
    fun `verifies independent artifacts concurrently and loads none when one fails`() {
        val pluginDirectory = createTempDirectory("gateway-plugin-parallel-integrity")
        val firstJar = createPluginJar(pluginDirectory.resolve("first.jar"))
        val secondJar = createPluginJar(pluginDirectory.resolve("second.jar"))
        val bothVerifiersEntered = CountDownLatch(2)
        val activeVerifiers = AtomicInteger()
        val maximumActiveVerifiers = AtomicInteger()
        val config = PluginsConfig(
            directory = pluginDirectory.toString(),
            artifacts = listOf(
                PluginArtifactConfig(
                    id = "test-plugin",
                    file = firstJar.fileName.toString(),
                    sha256 = sha256(firstJar),
                ),
                PluginArtifactConfig(
                    id = "second-plugin",
                    file = secondJar.fileName.toString(),
                    sha256 = "0".repeat(64),
                ),
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayPluginLoader.loadWithIntegrityVerifier(config, pluginDirectory) { path ->
                val active = activeVerifiers.incrementAndGet()
                maximumActiveVerifiers.updateAndGet { previous -> maxOf(previous, active) }
                bothVerifiersEntered.countDown()
                try {
                    assertTrue(bothVerifiersEntered.await(5, TimeUnit.SECONDS))
                    sha256(path)
                } finally {
                    activeVerifiers.decrementAndGet()
                }
            }
        }

        assertEquals(2, maximumActiveVerifiers.get())
        assertTrue(error.message.orEmpty().contains("failed SHA-256 verification"))
        assertTrue(!error.message.orEmpty().contains("descriptor id"))
    }

    @Test
    fun `does not replace an artifact created while its download is in progress`() {
        val sourceDirectory = createTempDirectory("gateway-plugin-race-source")
        val pluginDirectory = createTempDirectory("gateway-plugin-race-cache")
        val sourceJar = createPluginJar(sourceDirectory.resolve("source.jar"))
        val target = pluginDirectory.resolve("test-plugin.jar")
        val concurrentContent = "concurrently-created-artifact".toByteArray()
        val config = PluginsConfig(
            directory = pluginDirectory.toString(),
            artifacts = listOf(
                PluginArtifactConfig(
                    id = "test-plugin",
                    file = target.fileName.toString(),
                    sha256 = sha256(sourceJar),
                    sourceUrl = "https://plugins.example.test/test-plugin.jar",
                ),
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayPluginLoader.load(config, pluginDirectory) { _, destination, _ ->
                Files.copy(sourceJar, destination, StandardCopyOption.REPLACE_EXISTING)
                Files.write(target, concurrentContent)
            }
        }

        assertTrue(error.message.orEmpty().contains("failed SHA-256 verification"))
        assertContentEquals(concurrentContent, Files.readAllBytes(target))
    }

    @Test
    fun `passes an artifact redirect allowlist only to a redirect aware fetcher`() {
        val sourceDirectory = createTempDirectory("gateway-plugin-redirect-source")
        val pluginDirectory = createTempDirectory("gateway-plugin-redirect-cache")
        val sourceJar = createPluginJar(sourceDirectory.resolve("source.jar"))
        val expectedHosts = setOf("release-assets.githubusercontent.com")
        var receivedHosts: Set<String>? = null
        val fetcher = object : RedirectAwarePluginArtifactFetcher {
            override fun fetch(sourceUrl: URI, destination: Path, maxBytes: Long) {
                error("redirect-aware overload must be used")
            }

            override fun fetch(
                sourceUrl: URI,
                destination: Path,
                maxBytes: Long,
                allowedRedirectHosts: Set<String>,
            ) {
                receivedHosts = allowedRedirectHosts
                Files.copy(sourceJar, destination, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        val config = PluginsConfig(
            directory = pluginDirectory.toString(),
            artifacts = listOf(
                PluginArtifactConfig(
                    id = "test-plugin",
                    file = "test-plugin.jar",
                    sha256 = sha256(sourceJar),
                    sourceUrl = "https://github.com/example/plugin/releases/download/v1/plugin.jar",
                    allowedRedirectHosts = expectedHosts,
                ),
            ),
        )

        val loaded = GatewayPluginLoader.load(
            config = config,
            configDirectory = pluginDirectory,
            artifactFetcher = fetcher,
        )
        loaded.providers.forEach { it.close() }
        loaded.close()

        assertEquals(expectedHosts, receivedHosts)
    }

    @Test
    fun `fails closed when a legacy fetcher cannot enforce configured redirect policy`() {
        val pluginDirectory = createTempDirectory("gateway-plugin-legacy-fetcher")
        var fetches = 0
        val config = PluginsConfig(
            directory = pluginDirectory.toString(),
            artifacts = listOf(
                PluginArtifactConfig(
                    id = "test-plugin",
                    file = "test-plugin.jar",
                    sha256 = "0".repeat(64),
                    sourceUrl = "https://github.com/example/plugin/releases/download/v1/plugin.jar",
                    allowedRedirectHosts = setOf("release-assets.githubusercontent.com"),
                ),
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayPluginLoader.load(config, pluginDirectory) { _, _, _ -> fetches++ }
        }

        assertEquals(0, fetches)
        assertTrue(error.message.orEmpty().contains("requires a redirect-aware artifact fetcher"))
    }

    @Test
    fun `resolves basic auth for a missing artifact and clears the resolved password`() {
        val sourceDirectory = createTempDirectory("gateway-plugin-basic-source")
        val pluginDirectory = createTempDirectory("gateway-plugin-basic-cache")
        val sourceJar = createPluginJar(sourceDirectory.resolve("source.jar"))
        val resolvedPassword = "package-token".toCharArray()
        val expectedHosts = setOf("github-registry-files.githubusercontent.com")
        var receivedPassword: CharArray? = null
        var receivedUsername: String? = null
        var receivedHosts: Set<String>? = null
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
                receivedUsername = username
                receivedPassword = password
                receivedHosts = allowedRedirectHosts
                Files.copy(sourceJar, destination, StandardCopyOption.REPLACE_EXISTING)
            }
        }
        val config = basicAuthConfig(pluginDirectory, sha256(sourceJar), expectedHosts)

        val loaded = GatewayPluginLoader.load(
            config = config,
            configDirectory = pluginDirectory,
            secretResolver = SecretResolver { resolvedPassword },
            artifactFetcher = fetcher,
        )
        loaded.providers.forEach { it.close() }
        loaded.close()

        assertEquals("Ghost-code94", receivedUsername)
        assertEquals(expectedHosts, receivedHosts)
        assertSame(resolvedPassword, receivedPassword)
        assertTrue(resolvedPassword.all { it == '\u0000' })
    }

    @Test
    fun `rejects an unresolved basic auth password without invoking the fetcher`() {
        val pluginDirectory = createTempDirectory("gateway-plugin-basic-unresolved")
        var fetches = 0
        val fetcher = recordingBasicAuthFetcher { fetches++ }

        val error = assertFailsWith<ConfigurationException> {
            GatewayPluginLoader.load(
                config = basicAuthConfig(pluginDirectory, "0".repeat(64)),
                configDirectory = pluginDirectory,
                secretResolver = SecretResolver { null },
                artifactFetcher = fetcher,
            )
        }

        assertEquals(0, fetches)
        assertTrue(error.message.orEmpty().contains("password could not be resolved"))
    }

    @Test
    fun `rejects and clears blank or control bearing basic auth passwords`() {
        listOf(
            CharArray(0),
            "   ".toCharArray(),
            "package-token\n".toCharArray(),
        ).forEach { resolvedPassword ->
            val pluginDirectory = createTempDirectory("gateway-plugin-basic-invalid")
            var fetches = 0
            val error = assertFailsWith<ConfigurationException> {
                GatewayPluginLoader.load(
                    config = basicAuthConfig(pluginDirectory, "0".repeat(64)),
                    configDirectory = pluginDirectory,
                    secretResolver = SecretResolver { resolvedPassword },
                    artifactFetcher = recordingBasicAuthFetcher { fetches++ },
                )
            }

            assertEquals(0, fetches)
            assertTrue(error.message.orEmpty().contains("password is not usable"))
            assertTrue(resolvedPassword.all { it == '\u0000' })
        }
    }

    @Test
    fun `fails closed before resolving auth when a custom fetcher is not basic auth capable`() {
        val pluginDirectory = createTempDirectory("gateway-plugin-basic-legacy")
        var resolutions = 0
        var fetches = 0

        val error = assertFailsWith<ConfigurationException> {
            GatewayPluginLoader.load(
                config = basicAuthConfig(pluginDirectory, "0".repeat(64)),
                configDirectory = pluginDirectory,
                secretResolver = SecretResolver {
                    resolutions++
                    "package-token".toCharArray()
                },
                artifactFetcher = PluginArtifactFetcher { _, _, _ -> fetches++ },
            )
        }

        assertEquals(0, resolutions)
        assertEquals(0, fetches)
        assertTrue(error.message.orEmpty().contains("requires a basic-auth-capable artifact fetcher"))
    }

    @Test
    fun `does not resolve basic auth or fetch when the pinned artifact is cached`() {
        val pluginDirectory = createTempDirectory("gateway-plugin-basic-cached")
        val cachedJar = createPluginJar(pluginDirectory.resolve("test-plugin.jar"))
        var resolutions = 0
        var fetches = 0

        val loaded = GatewayPluginLoader.load(
            config = basicAuthConfig(pluginDirectory, sha256(cachedJar)),
            configDirectory = pluginDirectory,
            secretResolver = SecretResolver {
                resolutions++
                error("a cached artifact must not resolve its acquisition secret")
            },
            artifactFetcher = PluginArtifactFetcher { _, _, _ -> fetches++ },
        )
        loaded.providers.forEach { it.close() }
        loaded.close()

        assertEquals(0, resolutions)
        assertEquals(0, fetches)
    }

    @Test
    fun `ordinary child first loading falls back to a host class missing from the plugin`() {
        val pluginDirectory = createTempDirectory("gateway-plugin-parent-fallback")
        val pluginJar = createPluginJar(pluginDirectory.resolve("test-plugin.jar"))

        val loaded = GatewayPluginLoader.load(cachedPluginConfig(pluginDirectory, pluginJar), pluginDirectory)
        try {
            assertEquals("host-child", loaded.providers.single().descriptor.version)
        } finally {
            loaded.providers.forEach { it.close() }
            loaded.close()
        }
    }

    @Test
    fun `child only package does not fall back to a host class missing from the plugin`() {
        val pluginDirectory = createTempDirectory("gateway-plugin-child-only")
        val pluginJar = createPluginJar(pluginDirectory.resolve("test-plugin.jar"))

        val error = assertFailsWith<ConfigurationException> {
            GatewayPluginLoader.load(
                config = cachedPluginConfig(pluginDirectory, pluginJar),
                configDirectory = pluginDirectory,
                childOnlyPackagePrefixes = setOf(HostOnlyPluginDependency::class.java.name),
            )
        }

        assertTrue(error.message.orEmpty().contains("invalid ServiceLoader declaration"))
    }

    @Test
    fun `parent first package takes precedence over an overlapping child only package`() {
        val pluginDirectory = createTempDirectory("gateway-plugin-parent-precedence")
        val pluginJar = createPluginJar(pluginDirectory.resolve("test-plugin.jar"))
        val sharedPrefix = SharedPluginDependency::class.java.name

        val loaded = GatewayPluginLoader.load(
            config = cachedPluginConfig(pluginDirectory, pluginJar),
            configDirectory = pluginDirectory,
            parentFirstPackagePrefixes = setOf(sharedPrefix),
            childOnlyPackagePrefixes = setOf(sharedPrefix),
        )
        try {
            assertEquals("host-parent", loaded.providers.single().descriptor.version)
        } finally {
            loaded.providers.forEach { it.close() }
            loaded.close()
        }
    }

    private fun cachedPluginConfig(pluginDirectory: Path, pluginJar: Path): PluginsConfig = PluginsConfig(
        directory = pluginDirectory.toString(),
        artifacts = listOf(
            PluginArtifactConfig(
                id = "test-plugin",
                file = pluginJar.fileName.toString(),
                sha256 = sha256(pluginJar),
            ),
        ),
    )

    private fun basicAuthConfig(
        pluginDirectory: Path,
        sha256: String,
        allowedRedirectHosts: Set<String> = setOf("github-registry-files.githubusercontent.com"),
    ): PluginsConfig = PluginsConfig(
        directory = pluginDirectory.toString(),
        artifacts = listOf(
            PluginArtifactConfig(
                id = "test-plugin",
                file = "test-plugin.jar",
                sha256 = sha256,
                sourceUrl = "https://maven.pkg.github.com/example/plugin/test-plugin.jar",
                allowedRedirectHosts = allowedRedirectHosts,
                basicAuth = PluginArtifactBasicAuthConfig(
                    username = "Ghost-code94",
                    passwordRef = "test://package-token",
                ),
            ),
        ),
    )

    private fun recordingBasicAuthFetcher(onFetch: () -> Unit): BasicAuthPluginArtifactFetcher =
        object : BasicAuthPluginArtifactFetcher {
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
                onFetch()
            }
        }

    private fun createPluginJar(path: Path): Path {
        val implementation = FixtureGatewayPlugin::class.java.name
        Files.newOutputStream(path).use { output ->
            JarOutputStream(output).use { jar ->
                jar.writeClass(FixtureGatewayPlugin::class.java)
                jar.writeClass(SharedPluginDependency::class.java)
                jar.putNextEntry(
                    JarEntry("META-INF/services/io.github.ghostcode94.gateway.spi.GatewayPluginProvider"),
                )
                jar.write("$implementation\n".toByteArray())
                jar.closeEntry()
            }
        }
        return path
    }

    private fun JarOutputStream.writeClass(type: Class<*>) {
        val classEntry = type.name.replace('.', '/') + ".class"
        val classBytes = checkNotNull(type.classLoader.getResourceAsStream(classEntry)).use { it.readBytes() }
        putNextEntry(JarEntry(classEntry))
        write(classBytes)
        closeEntry()
    }

    private fun sha256(path: Path): String = MessageDigest.getInstance("SHA-256")
        .digest(Files.readAllBytes(path))
        .joinToString("") { byte -> "%02x".format(byte) }
}

class FixtureGatewayPlugin : GatewayPluginProvider {
    override val descriptor: PluginDescriptor = PluginDescriptor(
        id = "test-plugin",
        version = "${HostOnlyPluginDependency.version}-${SharedPluginDependency.owner(javaClass.classLoader)}",
        spiVersion = GatewaySpi.VERSION,
        providerTypes = emptySet(),
    )
    override val authenticationProviderFactories: Collection<AuthenticationProviderFactory> = emptyList()
}

object HostOnlyPluginDependency {
    val version: String = "host"
}

object SharedPluginDependency {
    fun owner(pluginClassLoader: ClassLoader): String =
        if (javaClass.classLoader === pluginClassLoader) "child" else "parent"
}
