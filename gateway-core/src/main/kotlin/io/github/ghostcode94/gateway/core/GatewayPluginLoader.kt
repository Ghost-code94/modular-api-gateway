package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.ConfigurationException
import io.github.ghostcode94.gateway.config.HostNormalizer
import io.github.ghostcode94.gateway.config.PluginArtifactConfig
import io.github.ghostcode94.gateway.config.PluginsConfig
import io.github.ghostcode94.gateway.spi.GatewayPluginProvider
import io.github.ghostcode94.gateway.spi.GatewaySpi
import io.github.ghostcode94.gateway.spi.SecretReference
import io.github.ghostcode94.gateway.spi.SecretResolver
import java.io.InputStream
import java.net.URI
import java.net.URLClassLoader
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.CharBuffer
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import java.time.Duration
import java.util.Base64
import java.util.ServiceConfigurationError
import java.util.ServiceLoader
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.logging.Logger

private val gatewayPluginStartupLogger = Logger.getLogger("modular.gateway.startup")

fun interface PluginArtifactFetcher {
    fun fetch(sourceUrl: URI, destination: Path, maxBytes: Long)
}

internal fun interface PluginArtifactIntegrityVerifier {
    fun sha256(path: Path): String
}

interface RedirectAwarePluginArtifactFetcher : PluginArtifactFetcher {
    fun fetch(
        sourceUrl: URI,
        destination: Path,
        maxBytes: Long,
        allowedRedirectHosts: Set<String>,
    )
}

interface BasicAuthPluginArtifactFetcher : RedirectAwarePluginArtifactFetcher {
    fun fetch(
        sourceUrl: URI,
        destination: Path,
        maxBytes: Long,
        allowedRedirectHosts: Set<String>,
        username: String,
        password: CharArray,
    )
}

internal data class PluginHttpResponse(
    val statusCode: Int,
    val headers: Map<String, List<String>>,
    val body: InputStream,
) {
    fun headerValues(name: String): List<String> =
        headers.entries.firstOrNull { (key, _) -> key.equals(name, ignoreCase = true) }?.value.orEmpty()
}

internal fun interface PluginHttpTransport {
    fun send(sourceUrl: URI, timeout: Duration, requestHeaders: Map<String, String>): PluginHttpResponse
}

private object JavaPluginHttpTransport : PluginHttpTransport {
    private val client = HttpClient.newBuilder()
        .connectTimeout(Duration.ofSeconds(5))
        .followRedirects(HttpClient.Redirect.NEVER)
        .build()

    override fun send(
        sourceUrl: URI,
        timeout: Duration,
        requestHeaders: Map<String, String>,
    ): PluginHttpResponse {
        val requestBuilder = HttpRequest.newBuilder(sourceUrl)
            .timeout(timeout)
            .GET()
        requestHeaders.forEach(requestBuilder::header)
        val request = requestBuilder.build()
        val response = client.send(request, HttpResponse.BodyHandlers.ofInputStream())
        return PluginHttpResponse(response.statusCode(), response.headers().map(), response.body())
    }
}

internal class BoundedHttpsPluginArtifactFetcher(
    private val transport: PluginHttpTransport,
    private val nanoTime: () -> Long = System::nanoTime,
    private val totalTimeout: Duration = Duration.ofSeconds(30),
) : BasicAuthPluginArtifactFetcher {
    override fun fetch(sourceUrl: URI, destination: Path, maxBytes: Long) =
        fetchInternal(sourceUrl, destination, maxBytes, emptySet(), null)

    override fun fetch(
        sourceUrl: URI,
        destination: Path,
        maxBytes: Long,
        allowedRedirectHosts: Set<String>,
    ) = fetchInternal(sourceUrl, destination, maxBytes, allowedRedirectHosts, null)

    override fun fetch(
        sourceUrl: URI,
        destination: Path,
        maxBytes: Long,
        allowedRedirectHosts: Set<String>,
        username: String,
        password: CharArray,
    ) {
        if (
            username.isBlank() ||
            ':' in username ||
            username.containsUnsafeControl() ||
            !password.isUsableSecret()
        ) {
            throw PluginDownloadException()
        }
        fetchInternal(
            sourceUrl,
            destination,
            maxBytes,
            allowedRedirectHosts,
            BasicAuthCredentials(username, password),
        )
    }

    private fun fetchInternal(
        sourceUrl: URI,
        destination: Path,
        maxBytes: Long,
        allowedRedirectHosts: Set<String>,
        basicAuth: BasicAuthCredentials?,
    ) {
        require(maxBytes > 0) { "maxBytes must be positive" }
        require(!totalTimeout.isNegative && !totalTimeout.isZero) { "totalTimeout must be positive" }
        val normalizedAllowedHosts = allowedRedirectHosts.mapTo(mutableSetOf()) { host ->
            normalizeConfiguredHost(host) ?: throw PluginDownloadException()
        }
        var current = validateHttpsUri(sourceUrl, redirect = false)
        val visited = mutableSetOf(current)
        var redirectCount = 0
        val deadline = nanoTime() + totalTimeout.toNanos()

        while (true) {
            val remaining = deadline - nanoTime()
            if (remaining <= 0) throw PluginDownloadException()
            val requestHeaders = if (redirectCount == 0 && basicAuth != null) {
                mapOf(AUTHORIZATION_HEADER to basicAuthorization(basicAuth))
            } else {
                emptyMap()
            }
            val response = transport.send(current, Duration.ofNanos(remaining), requestHeaders)
            response.body.use { body ->
                when (response.statusCode) {
                    200 -> {
                        validateDeclaredLength(response, maxBytes)
                        copyBounded(body, destination, maxBytes, deadline)
                        return
                    }

                    in REDIRECT_STATUSES -> {
                        if (redirectCount >= MAX_REDIRECTS) throw PluginDownloadException()
                        val locations = response.headerValues("Location")
                        if (locations.size != 1 || locations.single().containsUnsafeControl()) {
                            throw PluginDownloadException()
                        }
                        val next = runCatching { current.resolve(locations.single()).normalize() }
                            .getOrElse { throw PluginDownloadException() }
                        val validated = validateHttpsUri(next, redirect = true)
                        val redirectHost = HostNormalizer.normalize(validated.host)
                            ?: throw PluginDownloadException()
                        if (redirectHost !in normalizedAllowedHosts || !visited.add(validated)) {
                            throw PluginDownloadException()
                        }
                        current = validated
                        redirectCount++
                    }

                    else -> throw PluginDownloadException()
                }
            }
        }
    }

    private fun validateDeclaredLength(response: PluginHttpResponse, maxBytes: Long) {
        val values = response.headerValues("Content-Length")
        if (values.size > 1) throw PluginDownloadException()
        val declaredLength = values.singleOrNull()?.toLongOrNull() ?: if (values.isEmpty()) -1L else {
            throw PluginDownloadException()
        }
        if (declaredLength < -1 || declaredLength > maxBytes) throw PluginDownloadException()
    }

    private fun copyBounded(input: InputStream, destination: Path, maxBytes: Long, deadline: Long) {
        val remaining = deadline - nanoTime()
        if (remaining <= 0) throw PluginDownloadException()
        val timedOut = AtomicBoolean(false)
        val timeoutTask = BODY_TIMEOUT_EXECUTOR.schedule(
            {
                timedOut.set(true)
                runCatching { input.close() }
            },
            remaining,
            TimeUnit.NANOSECONDS,
        )
        try {
            Files.newOutputStream(destination, StandardOpenOption.TRUNCATE_EXISTING).buffered().use { output ->
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                var total = 0L
                while (true) {
                    if (nanoTime() >= deadline) throw PluginDownloadException()
                    val read = input.read(buffer)
                    if (read < 0) break
                    total += read
                    if (total > maxBytes) throw PluginDownloadException()
                    output.write(buffer, 0, read)
                }
            }
            if (timedOut.get() || nanoTime() >= deadline) throw PluginDownloadException()
        } catch (cause: Exception) {
            if (timedOut.get()) throw PluginDownloadException()
            throw cause
        } finally {
            timeoutTask.cancel(false)
        }
    }

    private fun validateHttpsUri(uri: URI, redirect: Boolean): URI {
        if (
            uri.scheme?.lowercase() != "https" ||
            uri.host.isNullOrBlank() ||
            uri.userInfo != null ||
            uri.fragment != null ||
            uri.rawAuthority?.endsWith(':') == true ||
            uri.port !in -1..65_535 ||
            uri.port == 0 ||
            (redirect && uri.port !in setOf(-1, 443)) ||
            uri.toString().containsUnsafeControl()
        ) {
            throw PluginDownloadException()
        }
        return uri
    }

    private fun normalizeConfiguredHost(host: String): String? =
        host.takeIf {
            it.isNotBlank() &&
                !it.contains("://") &&
                !it.contains(':') &&
                !it.contains('/') &&
                !it.contains('@') &&
                !it.containsUnsafeControl()
        }?.let(HostNormalizer::normalize)

    private fun String.containsUnsafeControl(): Boolean = codePoints().anyMatch { value ->
        Character.isISOControl(value) ||
            Character.getType(value) == Character.LINE_SEPARATOR.toInt() ||
            Character.getType(value) == Character.PARAGRAPH_SEPARATOR.toInt()
    }

    private fun basicAuthorization(credentials: BasicAuthCredentials): String {
        val clearText = CharArray(credentials.username.length + 1 + credentials.password.size)
        val encodedBytes: ByteArray
        try {
            credentials.username.forEachIndexed { index, character -> clearText[index] = character }
            clearText[credentials.username.length] = ':'
            credentials.password.copyInto(clearText, credentials.username.length + 1)
            val byteBuffer = StandardCharsets.UTF_8.newEncoder().encode(CharBuffer.wrap(clearText))
            encodedBytes = ByteArray(byteBuffer.remaining())
            byteBuffer.get(encodedBytes)
        } finally {
            clearText.fill('\u0000')
        }
        return try {
            "Basic ${Base64.getEncoder().encodeToString(encodedBytes)}"
        } finally {
            encodedBytes.fill(0)
        }
    }

    companion object {
        private val REDIRECT_STATUSES = setOf(301, 302, 303, 307, 308)
        private const val MAX_REDIRECTS = 3
        private const val AUTHORIZATION_HEADER = "Authorization"
        private val BODY_TIMEOUT_EXECUTOR = Executors.newSingleThreadScheduledExecutor { task ->
            Thread.ofPlatform()
                .daemon(true)
                .name("gateway-plugin-download-timeout")
                .unstarted(task)
        }
    }

    private class BasicAuthCredentials(
        val username: String,
        val password: CharArray,
    )
}

object HttpsPluginArtifactFetcher : BasicAuthPluginArtifactFetcher by
    BoundedHttpsPluginArtifactFetcher(JavaPluginHttpTransport)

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
        childOnlyPackagePrefixes: Collection<String> = emptyList(),
        artifactFetcher: PluginArtifactFetcher = HttpsPluginArtifactFetcher,
    ): LoadedGatewayPlugins = loadInternal(
        config = config,
        configDirectory = configDirectory,
        secretResolver = EnvironmentSecretResolver(),
        parentFirstPackagePrefixes = parentFirstPackagePrefixes,
        childOnlyPackagePrefixes = childOnlyPackagePrefixes,
        artifactFetcher = artifactFetcher,
    )

    fun load(
        config: PluginsConfig,
        configDirectory: Path,
        secretResolver: SecretResolver,
        parentFirstPackagePrefixes: Collection<String> = emptyList(),
        childOnlyPackagePrefixes: Collection<String> = emptyList(),
        artifactFetcher: PluginArtifactFetcher = HttpsPluginArtifactFetcher,
    ): LoadedGatewayPlugins = loadInternal(
        config = config,
        configDirectory = configDirectory,
        secretResolver = secretResolver,
        parentFirstPackagePrefixes = parentFirstPackagePrefixes,
        childOnlyPackagePrefixes = childOnlyPackagePrefixes,
        artifactFetcher = artifactFetcher,
    )

    internal fun loadWithIntegrityVerifier(
        config: PluginsConfig,
        configDirectory: Path,
        integrityVerifier: PluginArtifactIntegrityVerifier,
    ): LoadedGatewayPlugins = loadInternal(
        config = config,
        configDirectory = configDirectory,
        secretResolver = EnvironmentSecretResolver(),
        parentFirstPackagePrefixes = emptyList(),
        childOnlyPackagePrefixes = emptyList(),
        artifactFetcher = HttpsPluginArtifactFetcher,
        integrityVerifier = integrityVerifier,
    )

    private fun loadInternal(
        config: PluginsConfig,
        configDirectory: Path,
        secretResolver: SecretResolver,
        parentFirstPackagePrefixes: Collection<String>,
        childOnlyPackagePrefixes: Collection<String>,
        artifactFetcher: PluginArtifactFetcher,
        integrityVerifier: PluginArtifactIntegrityVerifier = PluginArtifactIntegrityVerifier(::sha256),
    ): LoadedGatewayPlugins {
        if (config.artifacts.isEmpty()) return LoadedGatewayPlugins.empty()

        val errors = mutableListOf<String>()
        val directory = resolvePluginDirectory(config.directory, configDirectory, errors)
        if (directory == null) throw ConfigurationException(errors)

        val providers = mutableListOf<GatewayPluginProvider>()
        val classLoaders = mutableListOf<URLClassLoader>()
        try {
            val preparedArtifacts = mutableListOf<PreparedPluginArtifact>()
            config.artifacts.forEach { artifact ->
                val artifactStartedAt = System.nanoTime()
                val jar = directory.resolve(artifact.file).normalize()
                if (jar.parent != directory || Files.isSymbolicLink(jar)) {
                    errors += "plugin artifact '${artifact.id}' must be a regular non-symlink file in plugins.directory"
                    return@forEach
                }
                if (!Files.exists(jar, LinkOption.NOFOLLOW_LINKS)) {
                    downloadArtifact(artifact, jar, directory, secretResolver, artifactFetcher, errors)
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
                preparedArtifacts += PreparedPluginArtifact(artifact, jar, before, artifactStartedAt)
            }

            val verifiedArtifacts = verifyArtifacts(preparedArtifacts, integrityVerifier, errors)
            if (errors.isNotEmpty()) throw ConfigurationException(errors.distinct())

            verifiedArtifacts.forEach { prepared ->
                val artifact = prepared.artifact
                val jar = prepared.jar
                val classLoader = PluginClassLoader(
                    arrayOf(jar.toUri().toURL()),
                    GatewayPluginProvider::class.java.classLoader,
                    parentFirstPackagePrefixes.toList(),
                    childOnlyPackagePrefixes.toList(),
                )
                classLoaders += classLoader
                val discoveryStartedAt = System.nanoTime()
                val discovered = discoverFromJar(jar, classLoader, artifact.id, errors)
                gatewayPluginStartupLogger.info(
                    "gateway.startup.plugin step=discovery artifactId=${artifact.id} " +
                        "durationMs=${(System.nanoTime() - discoveryStartedAt) / 1_000_000}"
                )
                if (discovered.size != 1) {
                    errors += "plugin artifact '${artifact.id}' must provide exactly one GatewayPluginProvider"
                    discovered.forEach { provider -> runCatching { provider.close() } }
                    return@forEach
                }
                val provider = discovered.single()
                providers += provider
                validateProvider(artifact.id, provider, errors)
                gatewayPluginStartupLogger.info(
                    "gateway.startup.plugin step=total artifactId=${artifact.id} " +
                        "durationMs=${(System.nanoTime() - prepared.startedAt) / 1_000_000}"
                )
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

    private fun verifyArtifacts(
        artifacts: List<PreparedPluginArtifact>,
        integrityVerifier: PluginArtifactIntegrityVerifier,
        errors: MutableList<String>,
    ): List<PreparedPluginArtifact> {
        if (artifacts.isEmpty()) return emptyList()
        if (artifacts.size == 1) {
            return listOfNotNull(verifyArtifact(artifacts.single(), integrityVerifier, errors))
        }

        val workerCount = minOf(
            artifacts.size,
            MAX_PARALLEL_INTEGRITY_CHECKS,
        )
        val executor = Executors.newFixedThreadPool(workerCount) { task ->
            Thread(task, "gateway-plugin-integrity").apply { isDaemon = true }
        }
        return try {
            val futures = artifacts.map { prepared ->
                executor.submit<PluginVerificationResult> {
                    val taskErrors = mutableListOf<String>()
                    val verified = verifyArtifact(prepared, integrityVerifier, taskErrors)
                    PluginVerificationResult(verified, taskErrors)
                }
            }
            futures.mapNotNull { future ->
                val result = try {
                    future.get()
                } catch (cause: InterruptedException) {
                    Thread.currentThread().interrupt()
                    throw ConfigurationException(listOf("plugin integrity verification was interrupted"))
                } catch (cause: ExecutionException) {
                    val failure = cause.cause
                    if (failure is VirtualMachineError) throw failure
                    if (failure is ThreadDeath) throw failure
                    throw ConfigurationException(listOf("plugin integrity verification failed"))
                }
                errors += result.errors
                result.artifact
            }
        } finally {
            executor.shutdownNow()
        }
    }

    private fun verifyArtifact(
        prepared: PreparedPluginArtifact,
        integrityVerifier: PluginArtifactIntegrityVerifier,
        errors: MutableList<String>,
    ): PreparedPluginArtifact? {
        val digestStartedAt = System.nanoTime()
        val actualDigest = try {
            integrityVerifier.sha256(prepared.jar)
        } catch (_: Exception) {
            errors += "plugin artifact '${prepared.artifact.id}' could not be verified"
            return null
        } finally {
            gatewayPluginStartupLogger.info(
                "gateway.startup.plugin step=integrity artifactId=${prepared.artifact.id} " +
                    "durationMs=${(System.nanoTime() - digestStartedAt) / 1_000_000}"
            )
        }
        val after = readAttributes(prepared.jar)
        if (after == null || fileChanged(prepared.attributes, after)) {
            errors += "plugin artifact '${prepared.artifact.id}' changed while its integrity was being verified"
            return null
        }
        if (!MessageDigest.isEqual(actualDigest.toByteArray(), prepared.artifact.sha256.toByteArray())) {
            errors += "plugin artifact '${prepared.artifact.id}' failed SHA-256 verification"
            return null
        }
        return prepared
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
        secretResolver: SecretResolver,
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
                val basicAuth = artifact.basicAuth
                if (basicAuth != null) {
                    if (artifactFetcher !is BasicAuthPluginArtifactFetcher) {
                        errors += "plugin artifact '${artifact.id}' basic authentication requires a basic-auth-capable artifact fetcher"
                        return
                    }
                    val password = try {
                        secretResolver.resolve(SecretReference(basicAuth.passwordRef))
                    } catch (_: Exception) {
                        null
                    }
                    if (password == null) {
                        errors += "plugin artifact '${artifact.id}' basic authentication password could not be resolved"
                        return
                    }
                    try {
                        if (!password.isUsableSecret()) {
                            errors += "plugin artifact '${artifact.id}' basic authentication password is not usable"
                            return
                        }
                        artifactFetcher.fetch(
                            uri,
                            temporary,
                            MAX_ARTIFACT_BYTES,
                            artifact.allowedRedirectHosts,
                            basicAuth.username,
                            password,
                        )
                    } finally {
                        password.fill('\u0000')
                    }
                } else if (artifactFetcher is RedirectAwarePluginArtifactFetcher) {
                    artifactFetcher.fetch(
                        uri,
                        temporary,
                        MAX_ARTIFACT_BYTES,
                        artifact.allowedRedirectHosts,
                    )
                } else if (artifact.allowedRedirectHosts.isEmpty()) {
                    artifactFetcher.fetch(uri, temporary, MAX_ARTIFACT_BYTES)
                } else {
                    errors += "plugin artifact '${artifact.id}' redirect policy requires a redirect-aware artifact fetcher"
                    return
                }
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
                Files.createLink(target, temporary)
            } catch (_: java.nio.file.FileAlreadyExistsException) {
                // Another process installed the same configured path; the normal verification path decides trust.
            } catch (_: UnsupportedOperationException) {
                errors += "plugin artifact '${artifact.id}' could not be installed with no-replace semantics"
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
    private const val MAX_PARALLEL_INTEGRITY_CHECKS = 2
    const val MAX_ARTIFACT_BYTES: Long = 64L * 1024L * 1024L

    private data class PreparedPluginArtifact(
        val artifact: PluginArtifactConfig,
        val jar: Path,
        val attributes: BasicFileAttributes,
        val startedAt: Long,
    )

    private data class PluginVerificationResult(
        val artifact: PreparedPluginArtifact?,
        val errors: List<String>,
    )
}

private class PluginClassLoader(
    urls: Array<java.net.URL>,
    parent: ClassLoader,
    private val parentFirstPackagePrefixes: List<String>,
    private val childOnlyPackagePrefixes: List<String>,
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
        val childOnly = childOnlyPackagePrefixes.any { prefix -> name.startsWith(prefix) }
        val loaded = when {
            parentFirst -> super.loadClass(name, false)
            childOnly -> findClass(name)
            else -> runCatching { findClass(name) }.getOrElse { super.loadClass(name, false) }
        }
        if (resolve) resolveClass(loaded)
        loaded
    }
}

private fun CharArray.isUsableSecret(): Boolean =
    isNotEmpty() && !all(Char::isWhitespace) && none { character ->
        Character.isISOControl(character) ||
            Character.getType(character) == Character.LINE_SEPARATOR.toInt() ||
            Character.getType(character) == Character.PARAGRAPH_SEPARATOR.toInt()
    }
