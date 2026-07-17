package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.ConfigurationException
import io.github.ghostcode94.gateway.config.PluginArtifactConfig
import io.github.ghostcode94.gateway.config.PluginsConfig
import io.github.ghostcode94.gateway.spi.GatewayPluginProvider
import io.github.ghostcode94.gateway.spi.GatewaySpi
import java.net.URLClassLoader
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Duration
import java.util.ServiceConfigurationError
import java.util.ServiceLoader

fun interface PluginArtifactFetcher {
    fun fetch(sourceUrl: URI, destination: Path, maxBytes: Long)
}

object HttpsPluginArtifactFetcher : PluginArtifactFetcher {
    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override fun fetch(sourceUrl: URI, destination: Path, maxBytes: Long) {
        val request = HttpRequest.newBuilder(sourceUrl)
            .timeout(Duration.ofSeconds(30))
            .GET()
            .build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        if (response.statusCode() != 200) {
            response.body().close()
            throw PluginDownloadException()
        }
        val declaredLength = response.headers().firstValueAsLong("Content-Length").orElse(-1)
        if (declaredLength > maxBytes) {
            response.body().close()
            throw PluginDownloadException()
        }
        response.body().use { input ->
            Files.newOutputStream(destination, StandardOpenOption.TRUNCATE_EXISTING).buffered().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) throw PluginDownloadException()
                    output.write(buffer, 0, read)
                }
            }
        }
    }
}

private class PluginDownloadException : IllegalStateException()

class LoadedGatewayPlugins internal constructor(
    val providers: List<GatewayPluginProvider>,
    private val classLoaders: List<URLClassLoader>,
) : AutoCloseable {
    override fun close() {
        classLoaders.asReversed().forEach { classLoader -> runCatching { classLoader.close() } }
    }

    companion object {
        fun empty(): LoadedGatewayPlugins = LoadedGatewayPlugins(emptyList(), emptyList())
    }
}

object GatewayPluginLoader {
    fun load(
        config: PluginsConfig,
        configDirectory: Path,
        parentFirstPackagePrefixes: Collection<String> = emptyList(),
        artifactFetcher: PluginArtifactFetcher = HttpsPluginArtifactFetcher,
    ): LoadedGatewayPlugins {
        if (config.artifacts.isEmpty()) return LoadedGatewayPlugins.empty()

        val errors = mutableListOf<String>()
        val directory = resolvePluginDirectory(config.directory, configDirectory, errors)
        if (directory == null) throw ConfigurationException(errors)

        val providers = mutableListOf<GatewayPluginProvider>()
        val classLoaders = mutableListOf<URLClassLoader>()
        try {
            config.artifacts.forEach { artifact ->
                val jar = directory.resolve(artifact.file).normalize()
                if (jar.parent != directory || Files.isSymbolicLink(jar)) {
                    errors += "plugin artifact '${artifact.id}' must be a regular non-symlink file in plugins.directory"
                    return@forEach
                }
                if (!Files.exists(jar, LinkOption.NOFOLLOW_LINKS)) {
                    downloadArtifact(artifact, jar, directory, artifactFetcher, errors)
                }
                val before = readAttributes(jar)
                if (before == null || !before.isRegularFile) {
                    errors += "plugin artifact '${artifact.id}' is not a regular file"
                    return@forEach
                }
                if (before.size() > MAX_ARTIFACT_BYTES) {
                    errors += "plugin artifact '${artifact.id}' exceeds the maximum artifact size"
                    return@forEach
                }
                val actualDigest = sha256(jar)
                val after = readAttributes(jar)
                if (after == null || fileChanged(before, after)) {
                    errors += "plugin artifact '${artifact.id}' changed while its integrity was being verified"
                    return@forEach
                }
                if (!MessageDigest.isEqual(actualDigest.toByteArray(), artifact.sha256.toByteArray())) {
                    errors += "plugin artifact '${artifact.id}' failed SHA-256 verification"
                    return@forEach
                }

                val classLoader = PluginClassLoader(
                    arrayOf(jar.toUri().toURL()),
                    GatewayPluginProvider::class.java.classLoader,
                    parentFirstPackagePrefixes.toList(),
                )
                classLoaders += classLoader
                val discovered = discoverFromJar(jar, classLoader, artifact.id, errors)
                if (discovered.size != 1) {
                    errors += "plugin artifact '${artifact.id}' must provide exactly one GatewayPluginProvider"
                    discovered.forEach { provider -> runCatching { provider.close() } }
                    return@forEach
                }
                val provider = discovered.single()
                providers += provider
                validateProvider(artifact.id, provider, errors)
            }

            providers
                .groupingBy { it.descriptor.id }
                .eachCount()
                .filterValues { it > 1 }
                .keys
                .forEach { errors += "plugin id '$it' is loaded more than once" }
            providers
                .flatMap { it.authenticationProviderFactories }
                .groupingBy { it.type }
                .eachCount()
                .filterValues { it > 1 }
                .keys
                .forEach { errors += "plugin authentication provider type '$it' is registered more than once" }
            providers
                .flatMap { it.rateLimitProviderFactories }
                .groupingBy { it.type }
                .eachCount()
                .filterValues { it > 1 }
                .keys
                .forEach { errors += "plugin rate limit provider type '$it' is registered more than once" }
            providers
                .flatMap { it.keyManagementProviderFactories }
                .groupingBy { it.type }
                .eachCount()
                .filterValues { it > 1 }
                .keys
                .forEach { errors += "plugin key-management provider type '$it' is registered more than once" }
            providers
                .flatMap { it.dataManagementProviderFactories }
                .groupingBy { it.type }
                .eachCount()
                .filterValues { it > 1 }
                .keys
                .forEach { errors += "plugin data-management provider type '$it' is registered more than once" }

            if (errors.isNotEmpty()) throw ConfigurationException(errors.distinct())
            return LoadedGatewayPlugins(providers.toList(), classLoaders.toList())
        } catch (cause: Throwable) {
            providers.asReversed().forEach { provider -> runCatching { provider.close() } }
            classLoaders.asReversed().forEach { classLoader -> runCatching { classLoader.close() } }
            if (cause is ConfigurationException) throw cause
            if (cause is VirtualMachineError || cause is ThreadDeath) throw cause
            throw ConfigurationException(listOf("plugin loading failed"))
        }
    }

    private fun resolvePluginDirectory(
        configured: String,
        configDirectory: Path,
        errors: MutableList<String>,
    ): Path? {
        val raw = runCatching { Path.of(configured) }.getOrNull()
        if (raw == null) {
            errors += "plugins.directory is not a valid filesystem path"
            return null
        }
        val resolved = (if (raw.isAbsolute) raw else configDirectory.resolve(raw)).normalize().toAbsolutePath()
        if (Files.isSymbolicLink(resolved) || !Files.isDirectory(resolved, LinkOption.NOFOLLOW_LINKS)) {
            errors += "plugins.directory must be an existing non-symlink directory when plugins are configured"
            return null
        }
        return resolved
    }

    private fun downloadArtifact(
        artifact: PluginArtifactConfig,
        target: Path,
        directory: Path,
        artifactFetcher: PluginArtifactFetcher,
        errors: MutableList<String>,
    ) {
        val sourceUrl = artifact.sourceUrl
        if (sourceUrl == null) {
            errors += "plugin artifact '${artifact.id}' is not a regular file"
            return
        }
        val uri = runCatching { URI(sourceUrl) }.getOrNull()
        if (uri == null || uri.scheme?.lowercase() != "https" || uri.host.isNullOrBlank()) {
            errors += "plugin artifact '${artifact.id}' has an invalid download URL"
            return
        }
        val temporary = try {
            Files.createTempFile(directory, ".gateway-plugin-", ".tmp")
        } catch (_: Exception) {
            errors += "plugin artifact '${artifact.id}' could not create a temporary download"
            return
        }
        try {
            try {
                artifactFetcher.fetch(uri, temporary, MAX_ARTIFACT_BYTES)
            } catch (_: Exception) {
                errors += "plugin artifact '${artifact.id}' could not be downloaded"
                return
            }
            val attributes = readAttributes(temporary)
            if (
                attributes == null ||
                !attributes.isRegularFile ||
                Files.isSymbolicLink(temporary) ||
                attributes.size() > MAX_ARTIFACT_BYTES
            ) {
                errors += "plugin artifact '${artifact.id}' download is not a valid bounded file"
                return
            }
            val actualDigest = sha256(temporary)
            if (!MessageDigest.isEqual(actualDigest.toByteArray(), artifact.sha256.toByteArray())) {
                errors += "plugin artifact '${artifact.id}' download failed SHA-256 verification"
                return
            }
            try {
                Files.move(temporary, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // Another process installed the same configured path; the normal verification path decides trust.
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                errors += "plugin artifact '${artifact.id}' could not be installed atomically"
            } catch (_: Exception) {
                errors += "plugin artifact '${artifact.id}' could not be installed"
            }
        } finally {
            runCatching { Files.deleteIfExists(temporary) }
        }
    }

    private fun discoverFromJar(
        jar: Path,
        classLoader: URLClassLoader,
        artifactId: String,
        errors: MutableList<String>,
    ): List<GatewayPluginProvider> = try {
        ServiceLoader.load(GatewayPluginProvider::class.java, classLoader)
            .stream()
            .filter { candidate -> implementationLocation(candidate.type()) == jar }
            .map { candidate -> candidate.get() }
            .toList()
    } catch (_: ServiceConfigurationError) {
        errors += "plugin artifact '$artifactId' has an invalid ServiceLoader declaration"
        emptyList()
    } catch (_: LinkageError) {
        errors += "plugin artifact '$artifactId' could not link against the gateway SPI"
        emptyList()
    } catch (_: Exception) {
        errors += "plugin artifact '$artifactId' could not be instantiated"
        emptyList()
    }

    private fun implementationLocation(type: Class<*>): Path? = runCatching {
        Path.of(type.protectionDomain.codeSource.location.toURI()).normalize().toAbsolutePath()
    }.getOrNull()

    private fun validateProvider(
        expectedId: String,
        provider: GatewayPluginProvider,
        errors: MutableList<String>,
    ) {
        val descriptor = try {
            provider.descriptor
        } catch (_: Exception) {
            errors += "plugin artifact '$expectedId' returned no usable descriptor"
            return
        }
        if (descriptor.id != expectedId) {
            errors += "plugin artifact '$expectedId' descriptor id must match its configured id"
        }
        if (!ID.matches(descriptor.id)) {
            errors += "plugin artifact '$expectedId' descriptor id is invalid"
        }
        if (descriptor.version.isBlank() || descriptor.version.containsUnsafeControl()) {
            errors += "plugin artifact '$expectedId' descriptor version is invalid"
        }
        if (descriptor.spiVersion != GatewaySpi.VERSION) {
            errors += "plugin artifact '$expectedId' requires unsupported gateway SPI version ${descriptor.spiVersion}"
        }
        val factories = try {
            provider.authenticationProviderFactories.toList()
        } catch (_: Exception) {
            errors += "plugin artifact '$expectedId' returned no usable provider factories"
            return
        }
        val factoryTypes = factories.map { it.type }
        if (factoryTypes.toSet() != descriptor.providerTypes) {
            errors += "plugin artifact '$expectedId' descriptor providerTypes do not match its factories"
        }
        if (factoryTypes.size != factoryTypes.toSet().size) {
            errors += "plugin artifact '$expectedId' registers a provider type more than once"
        }
        factoryTypes.filterNot(ID::matches).forEach {
            errors += "plugin artifact '$expectedId' returned an invalid provider type"
        }
        val rateLimitTypes = provider.rateLimitProviderFactories.map { it.type }
        if (rateLimitTypes.toSet() != descriptor.rateLimitProviderTypes) {
            errors += "plugin artifact '$expectedId' descriptor rateLimitProviderTypes do not match its factories"
        }
        if (rateLimitTypes.size != rateLimitTypes.toSet().size) {
            errors += "plugin artifact '$expectedId' registers a rate limit provider type more than once"
        }
        rateLimitTypes.filterNot(ID::matches).forEach {
            errors += "plugin artifact '$expectedId' returned an invalid rate limit provider type"
        }
        val keyManagementTypes = provider.keyManagementProviderFactories.map { it.type }
        if (keyManagementTypes.toSet() != descriptor.keyManagementProviderTypes) {
            errors += "plugin artifact '$expectedId' descriptor keyManagementProviderTypes do not match its factories"
        }
        if (keyManagementTypes.size != keyManagementTypes.toSet().size) {
            errors += "plugin artifact '$expectedId' registers a key-management provider type more than once"
        }
        keyManagementTypes.filterNot(ID::matches).forEach {
            errors += "plugin artifact '$expectedId' returned an invalid key-management provider type"
        }
        val dataManagementTypes = provider.dataManagementProviderFactories.map { it.type }
        if (dataManagementTypes.toSet() != descriptor.dataManagementProviderTypes) {
            errors += "plugin artifact '$expectedId' descriptor dataManagementProviderTypes do not match its factories"
        }
        if (dataManagementTypes.size != dataManagementTypes.toSet().size) {
            errors += "plugin artifact '$expectedId' registers a data-management provider type more than once"
        }
        dataManagementTypes.filterNot(ID::matches).forEach {
            errors += "plugin artifact '$expectedId' returned an invalid data-management provider type"
        }
    }

    private fun readAttributes(path: Path): BasicFileAttributes? = runCatching {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    }.getOrNull()

    private fun fileChanged(before: BasicFileAttributes, after: BasicFileAttributes): Boolean =
        before.size() != after.size() ||
            before.lastModifiedTime() != after.lastModifiedTime() ||
            before.fileKey() != after.fileKey()

    private fun sha256(path: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(path).buffered().use { input ->
            val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
            while (true) {
                val read = input.read(buffer)
                if (read < 0) break
                digest.update(buffer, 0, read)
            }
        }
        return digest.digest().joinToString("") { byte -> "%02x".format(byte) }
    }

    private fun String.containsUnsafeControl(): Boolean = any { it == '\r' || it == '\n' || it.code < 0x20 }

    private val ID = Regex("^[a-z][a-z0-9._-]{1,63}$")
    const val MAX_ARTIFACT_BYTES: Long = 64L * 1024L * 1024L
}

private class PluginClassLoader(
    urls: Array<java.net.URL>,
    parent: ClassLoader,
    private val parentFirstPackagePrefixes: List<String>,
) : URLClassLoader(urls, parent) {
    override fun loadClass(name: String, resolve: Boolean): Class<*> = synchronized(getClassLoadingLock(name)) {
        findLoadedClass(name)?.let { return@synchronized it }
        val parentFirst = name.startsWith("java.") ||
            name.startsWith("javax.") ||
            name.startsWith("kotlin.") ||
            name.startsWith("kotlinx.") ||
            name.startsWith("org.slf4j.") ||
            name.startsWith("io.github.ghostcode94.gateway.spi.") ||
            parentFirstPackagePrefixes.any { prefix -> name.startsWith(prefix) }
        val loaded = if (parentFirst) {
            super.loadClass(name, false)
        } else {
            runCatching { findClass(name) }.getOrElse { super.loadClass(name, false) }
        }
        if (resolve) resolveClass(loaded)
        loaded
    }
}
