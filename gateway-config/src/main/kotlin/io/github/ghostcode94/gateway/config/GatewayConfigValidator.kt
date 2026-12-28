package io.github.ghostcode94.gateway.config

import io.github.ghostcode94.gateway.spi.AuthenticationProviderFactory
import io.github.ghostcode94.gateway.spi.DataManagementProviderFactory
import io.github.ghostcode94.gateway.spi.KeyManagementProviderFactory
import io.github.ghostcode94.gateway.spi.RateLimitProviderFactory
import java.net.URI

class ConfigurationException(val errors: List<String>) : IllegalArgumentException(
    errors.joinToString(prefix = "Invalid gateway configuration:\n- ", separator = "\n- "),
)

class GatewayConfigValidator {
    private val idPattern = Regex("^[a-z][a-z0-9._-]{1,63}$")
    private val pluginFilePattern = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,254}\\.jar$")
    private val sha256Pattern = Regex("^[0-9a-f]{64}$")
    private val headerNamePattern = Regex("^[!#\\x24%&'*+.^_`|~0-9A-Za-z-]+\$")
    private val supportedMethods = setOf("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE", "OPTIONS")

    fun validateBase(config: GatewayConfig) {
        val errors = collectBaseErrors(config)
        if (errors.isNotEmpty()) throw ConfigurationException(errors.distinct())
    }

    fun validate(
        config: GatewayConfig,
        providerFactories: Collection<AuthenticationProviderFactory>,
        rateLimitProviderFactories: Collection<RateLimitProviderFactory> = emptyList(),
        keyManagementProviderFactories: Collection<KeyManagementProviderFactory> = emptyList(),
        dataManagementProviderFactories: Collection<DataManagementProviderFactory> = emptyList(),
    ) {
        val errors = collectBaseErrors(config)
        val duplicateTypes = providerFactories.groupingBy { it.type }.eachCount().filterValues { it > 1 }.keys
        duplicateTypes.forEach { errors += "authentication provider type '$it' is registered more than once" }
        val factories = providerFactories.associateBy { it.type }
        val duplicateRateLimitTypes = rateLimitProviderFactories
            .groupingBy { it.type }
            .eachCount()
            .filterValues { it > 1 }
            .keys
        duplicateRateLimitTypes.forEach { errors += "rate limit provider type '$it' is registered more than once" }
        val rateLimitFactories = rateLimitProviderFactories.associateBy { it.type }
        val duplicateKeyManagementTypes = keyManagementProviderFactories
            .groupingBy { it.type }
            .eachCount()
            .filterValues { it > 1 }
            .keys
        duplicateKeyManagementTypes.forEach { errors += "key-management provider type '$it' is registered more than once" }
        val keyManagementFactories = keyManagementProviderFactories.associateBy { it.type }
        val duplicateDataManagementTypes = dataManagementProviderFactories
            .groupingBy { it.type }
            .eachCount()
            .filterValues { it > 1 }
            .keys
        duplicateDataManagementTypes.forEach { errors += "data-management provider type '$it' is registered more than once" }
        val dataManagementFactories = dataManagementProviderFactories.associateBy { it.type }

        config.auth.providers.forEach { (id, provider) ->
            val factory = factories[provider.type]
            if (factory == null) {
                errors += "auth provider '$id' has unsupported type '${provider.type}'"
            } else {
                val providerErrors = try {
                    factory.validate(provider.options.toMap())
                } catch (_: Exception) {
                    listOf("plugin validation failed")
                }
                providerErrors.forEach { error ->
                    errors += "auth provider '$id' (${provider.type}): $error"
                }
            }
        }

        config.rateLimit.providers.forEach { (id, provider) ->
            val factory = rateLimitFactories[provider.type]
            if (factory == null) {
                errors += "rate limit provider '$id' has unsupported type '${provider.type}'"
            } else {
                val providerErrors = try {
                    factory.validate(provider.options.toMap())
                } catch (_: Exception) {
                    listOf("plugin validation failed")
                }
                providerErrors.forEach { error ->
                    errors += "rate limit provider '$id' (${provider.type}): $error"
                }
            }
        }

        config.keyManagement.providers.forEach { (id, provider) ->
            val factory = keyManagementFactories[provider.type]
            if (factory == null) {
                errors += "key-management provider '$id' has unsupported type '${provider.type}'"
            } else {
                val providerErrors = try {
                    factory.validate(provider.options.toMap())
                } catch (_: Exception) {
                    listOf("plugin validation failed")
                }
                providerErrors.forEach { error ->
                    errors += "key-management provider '$id' (${provider.type}): $error"
                }
            }
        }

        config.dataManagement.providers.forEach { (id, provider) ->
            val factory = dataManagementFactories[provider.type]
            if (factory == null) {
                errors += "data-management provider '$id' has unsupported type '${provider.type}'"
            } else {
                val providerErrors = try {
                    factory.validate(provider.options.toMap())
                } catch (_: Exception) {
                    listOf("plugin validation failed")
                }
                providerErrors.forEach { error ->
                    errors += "data-management provider '$id' (${provider.type}): $error"
                }
            }
        }

        if (errors.isNotEmpty()) throw ConfigurationException(errors.distinct())
    }

    /** Structural compatibility alias. Full startup validation also requires provider factories. */
    fun validate(config: GatewayConfig) = validateBase(config)

    private fun collectBaseErrors(config: GatewayConfig): MutableList<String> {
        val errors = mutableListOf<String>()

        if (config.version != 1) errors += "version must be 1"
        if (config.service.name.isBlank()) errors += "service.name must not be blank"
        if (config.service.name.containsUnsafeControl()) {
            errors += "service.name must be a single-line value without control characters"
        }
        if (config.service.environment.containsUnsafeControl()) {
            errors += "service.environment must be a single-line value without control characters"
        }
        if (config.server.host.isBlank()) errors += "server.host must not be blank"
        if (config.server.host.containsUnsafeControl()) {
            errors += "server.host must be a single-line value without control characters"
        }
        if (config.server.port !in 1..65_535) errors += "server.port must be between 1 and 65535"
        if (config.server.externalScheme != null && config.server.externalScheme !in setOf("http", "https")) {
            errors += "server.externalScheme must be http or https when configured"
        }
        config.server.trustedProxyClientIpHeader?.let { header ->
            val normalized = header.lowercase()
            if (!headerNamePattern.matches(header)) {
                errors += "server.trustedProxyClientIpHeader must be a valid HTTP header name"
            } else if (
                normalized in GatewayManagedHeaders.hopByHop ||
                normalized in setOf("authorization", "content-length", "content-type", "cookie", "host")
            ) {
                errors += "server.trustedProxyClientIpHeader must not reuse a protocol or credential header"
            }
        }
        if (config.server.shutdownGraceMillis < 0) errors += "server.shutdownGraceMillis must not be negative"
        if (config.server.shutdownTimeoutMillis <= 0) errors += "server.shutdownTimeoutMillis must be positive"
        if (config.security.maxRequestBodyBytes <= 0) errors += "security.maxRequestBodyBytes must be positive"
        if (config.security.maxWebSocketFrameBytes !in 1..16_777_216) {
            errors += "security.maxWebSocketFrameBytes must be between 1 and 16777216"
        }
        if (config.security.webSocketFrameQueueCapacity !in 1..64) {
            errors += "security.webSocketFrameQueueCapacity must be between 1 and 64"
        }
        if (config.security.maxWebSocketConnectionMillis !in 1_000..86_400_000) {
            errors += "security.maxWebSocketConnectionMillis must be between 1000 and 86400000"
        }

        if (config.plugins.directory.isBlank()) errors += "plugins.directory must not be blank"
        if (config.plugins.directory.containsUnsafeControl()) {
            errors += "plugins.directory must be a single-line value without control characters"
        }
        val duplicatePluginIds = config.plugins.artifacts.groupingBy { it.id }.eachCount().filterValues { it > 1 }.keys
        duplicatePluginIds.forEach { errors += "plugin artifact id '$it' is duplicated" }
        val duplicatePluginFiles = config.plugins.artifacts.groupingBy { it.file }.eachCount().filterValues { it > 1 }.keys
        duplicatePluginFiles.forEach { errors += "plugin artifact file '$it' is configured more than once" }
        config.plugins.artifacts.forEach { artifact ->
            validateId("plugin artifact", artifact.id, errors)
            if (!pluginFilePattern.matches(artifact.file)) {
                errors += "plugin artifact '${artifact.id}' file must be a single .jar filename without directories"
            }
            if (!sha256Pattern.matches(artifact.sha256)) {
                errors += "plugin artifact '${artifact.id}' sha256 must be 64 lowercase hexadecimal characters"
            }
            artifact.sourceUrl?.let { sourceUrl ->
                val uri = runCatching { URI(sourceUrl) }.getOrNull()
                if (
                    uri == null ||
                    uri.scheme?.lowercase() != "https" ||
                    uri.host.isNullOrBlank() ||
                    uri.userInfo != null ||
                    uri.fragment != null ||
                    uri.port !in -1..65_535 ||
                    uri.port == 0 ||
                    sourceUrl.containsUnsafeControl()
                ) {
                    errors += "plugin artifact '${artifact.id}' sourceUrl must be an absolute HTTPS URL without credentials or fragment"
                }
            }
            if (artifact.sourceUrl == null && artifact.allowedRedirectHosts.isNotEmpty()) {
                errors += "plugin artifact '${artifact.id}' allowedRedirectHosts requires sourceUrl"
            }
            artifact.allowedRedirectHosts.forEach { host ->
                validateHost("plugin artifact '${artifact.id}' allowed redirect host", host, errors)
            }
            artifact.basicAuth?.let { basicAuth ->
                if (artifact.sourceUrl == null) {
                    errors += "plugin artifact '${artifact.id}' basicAuth requires sourceUrl"
                }
                if (
                    basicAuth.username.isBlank() ||
                    basicAuth.username.containsUnsafeControl() ||
                    ':' in basicAuth.username
                ) {
                    errors += "plugin artifact '${artifact.id}' basicAuth.username must be nonblank, single-line, and must not contain ':'"
                }
                if (basicAuth.passwordRef.isBlank() || basicAuth.passwordRef.containsUnsafeControl()) {
                    errors += "plugin artifact '${artifact.id}' basicAuth.passwordRef requires a valid secret reference"
                }
            }
        }

        validatePath("management.livePath", config.management.livePath, errors)
        validatePath("management.readyPath", config.management.readyPath, errors)
        if (config.management.livePath == config.management.readyPath) {
            errors += "management live and ready paths must be different"
        }
        config.management.hosts.forEach { validateHost("management.hosts", it, errors) }

        config.security.responseHeaders.forEach { (name, value) ->
            if (!headerNamePattern.matches(name)) {
                errors += "security response header '$name' is not a valid HTTP header name"
            }
            if (name.lowercase() in GatewayManagedHeaders.response) {
                errors += "security response header '$name' is managed by the gateway runtime"
            }
            if (value.containsUnsafeControl()) {
                errors += "security response header '$name' must be a single-line value without control characters"
            }
        }
        config.security.responseHeaders.keys
            .groupingBy(String::lowercase)
            .eachCount()
            .filterValues { it > 1 }
            .keys
            .forEach { errors += "security response header '$it' is configured more than once ignoring case" }

        config.auth.providers.forEach { (id, provider) ->
            validateId("auth provider", id, errors)
            if (id == "anonymous") errors += "auth provider id 'anonymous' is reserved for public access"
            if (!idPattern.matches(provider.type)) {
                errors += "auth provider '$id' type '${provider.type}' must match ${idPattern.pattern}"
            }
        }

        config.rateLimit.providers.forEach { (id, provider) ->
            validateId("rate limit provider", id, errors)
            if (!idPattern.matches(provider.type)) {
                errors += "rate limit provider '$id' type '${provider.type}' must match ${idPattern.pattern}"
            }
        }

        config.keyManagement.providers.forEach { (id, provider) ->
            validateId("key-management provider", id, errors)
            if (!idPattern.matches(provider.type)) {
                errors += "key-management provider '$id' type '${provider.type}' must match ${idPattern.pattern}"
            }
        }

        config.dataManagement.providers.forEach { (id, provider) ->
            validateId("data-management provider", id, errors)
            if (!idPattern.matches(provider.type)) {
                errors += "data-management provider '$id' type '${provider.type}' must match ${idPattern.pattern}"
            }
        }

        val duplicateRouteIds = config.routes.groupingBy { it.id }.eachCount().filterValues { it > 1 }.keys
        duplicateRouteIds.forEach { errors += "route id '$it' is duplicated" }

        config.routes.forEach { route ->
            validateId("route", route.id, errors)
            if (route.match.hosts.isEmpty()) errors += "route '${route.id}' must declare at least one host"
            route.match.hosts.forEach { validateHost("route '${route.id}' host", it, errors) }
            validatePath("route '${route.id}' pathPrefix", route.match.pathPrefix, errors)

            val methods = route.match.methods.map { it.uppercase() }
            if (methods.isEmpty()) errors += "route '${route.id}' must declare at least one method"
            methods.filterNot { it in supportedMethods }.forEach {
                errors += "route '${route.id}' uses unsupported method '$it'"
            }
            if (route.upstream.websocket && methods.toSet() != setOf("GET")) {
                errors += "route '${route.id}' enables websocket and must declare only the GET method"
            }
            if (route.upstream.websocket && route.upstream.websocketOrigins.isEmpty()) {
                errors += "route '${route.id}' enables websocket and must declare at least one websocket origin"
            }
            if (!route.upstream.websocket && route.upstream.websocketOrigins.isNotEmpty()) {
                errors += "route '${route.id}' declares websocket origins without enabling websocket"
            }
            if (
                route.upstream.websocket &&
                route.upstream.requestHeaders.keys.any { it.equals("Origin", ignoreCase = true) }
            ) {
                errors += "route '${route.id}' websocket upstream must preserve the validated Origin header"
            }
            val normalizedOrigins = route.upstream.websocketOrigins.mapNotNull { origin ->
                WebSocketOriginNormalizer.normalize(origin).also { normalized ->
                    if (normalized == null) {
                        errors += "route '${route.id}' websocket origin '$origin' must be an absolute HTTP(S) origin without credentials, path, query, or fragment"
                    }
                }
            }
            if (normalizedOrigins.toSet().size != normalizedOrigins.size) {
                errors += "route '${route.id}' websocket origins must be unique after normalization"
            }

            validateUpstream(route, errors)
            val auth = route.policies.auth
            if (auth != "anonymous" && auth !in config.auth.providers) {
                errors += "route '${route.id}' references unknown auth provider '$auth'"
            }
            val duplicateRateLimitPolicyIds = route.policies.rateLimits
                .groupingBy { it.policyId }
                .eachCount()
                .filterValues { it > 1 }
                .keys
            duplicateRateLimitPolicyIds.forEach {
                errors += "route '${route.id}' rate-limit policy '$it' is configured more than once"
            }
            route.policies.rateLimits.forEach { policy ->
                validateId("route '${route.id}' rate-limit policy", policy.policyId, errors)
                if (policy.provider !in config.rateLimit.providers) {
                    errors += "route '${route.id}' rate-limit policy '${policy.policyId}' references unknown provider '${policy.provider}'"
                }
                if (policy.limit !in 1..1_000_000) {
                    errors += "route '${route.id}' rate-limit policy '${policy.policyId}' limit must be between 1 and 1000000"
                }
                if (policy.windowSeconds !in 1..2_592_000) {
                    errors += "route '${route.id}' rate-limit policy '${policy.policyId}' windowSeconds must be between 1 and 2592000"
                }
                if (policy.subject == RouteRateLimitSubject.IDENTITY_SUBJECT && auth == "anonymous") {
                    errors += "route '${route.id}' rate-limit policy '${policy.policyId}' requires authenticated identity"
                }
            }
        }

        val conflictingRoutes = config.routes
            .flatMap { route ->
                route.match.hosts.flatMap { host ->
                    route.match.methods.map { method ->
                        Triple(normalizeHost(host), route.match.pathPrefix, method.uppercase()) to route.id
                    }
                }
            }
            .groupBy({ it.first }, { it.second })
            .filterValues { it.size > 1 }
        conflictingRoutes.forEach { (match, ids) ->
            errors += "routes ${ids.joinToString()} have the same host/path/method match $match"
        }

        return errors
    }

    private fun validateId(kind: String, id: String, errors: MutableList<String>) {
        if (!idPattern.matches(id)) errors += "$kind id '$id' must match ${idPattern.pattern}"
    }

    private fun validatePath(name: String, path: String, errors: MutableList<String>) {
        if (!path.startsWith('/')) errors += "$name must start with '/'"
        if (path.contains('?') || path.contains('#')) errors += "$name must not contain a query or fragment"
        if (path.contains('{') || path.contains('}') || path.contains('*')) {
            errors += "$name must be a literal path, not a route template"
        }
        if (path.contains('%') || PathCanonicalizer.canonicalize(path) != path) {
            errors += "$name must be canonical and must not contain escapes, backslashes, semicolons, empty segments, dot segments, or control characters"
        }
        if (path.length > 1 && path.endsWith('/')) errors += "$name must not end with '/'"
    }

    private fun validateHost(name: String, host: String, errors: MutableList<String>) {
        val normalized = normalizeHost(host)
        if (
            normalized == null ||
            host.contains("://") ||
            host.contains(':') ||
            host.contains('/') ||
            host.contains('@') ||
            host.any { it.isWhitespace() }
        ) {
            errors += "$name '$host' must be a hostname without scheme, credentials, path, or port"
        }
    }

    private fun validateUpstream(route: RouteConfig, errors: MutableList<String>) {
        val uri = runCatching { URI(route.upstream.url) }.getOrNull()
        if (
            uri == null ||
            uri.scheme?.lowercase() !in setOf("http", "https") ||
            uri.host.isNullOrBlank() ||
            uri.userInfo != null ||
            uri.query != null ||
            uri.fragment != null ||
            uri.rawAuthority?.endsWith(':') == true ||
            uri.port !in -1..65_535 ||
            uri.port == 0
        ) {
            errors += "route '${route.id}' upstream.url must be an absolute http(s) URL without credentials, query, or fragment"
        }
        val rawPath = uri?.rawPath.orEmpty()
        if (rawPath.isNotEmpty() && (rawPath.contains('%') || PathCanonicalizer.canonicalize(rawPath) != rawPath)) {
            errors += "route '${route.id}' upstream.url path must be canonical and must not contain escapes, backslashes, semicolons, empty segments, dot segments, or control characters"
        }
        if (route.upstream.connectTimeoutMillis <= 0) {
            errors += "route '${route.id}' connect timeout must be positive"
        }
        if (route.upstream.requestTimeoutMillis <= 0) {
            errors += "route '${route.id}' request timeout must be positive"
        }
        route.upstream.requestHeaders.forEach { (name, secretRef) ->
            if (!headerNamePattern.matches(name)) {
                errors += "route '${route.id}' upstream request header '$name' is not a valid HTTP header name"
            } else if (GatewayManagedHeaders.isForbiddenCredentialHeader(name)) {
                errors += "route '${route.id}' upstream request header '$name' is managed by the gateway runtime"
            }
            if (secretRef.isBlank() || secretRef.containsUnsafeControl()) {
                errors += "route '${route.id}' upstream request header '$name' requires a valid secret reference"
            }
        }
        route.upstream.requestHeaders.keys
            .groupingBy(String::lowercase)
            .eachCount()
            .filterValues { it > 1 }
            .keys
            .forEach {
                errors += "route '${route.id}' upstream request header '$it' is configured more than once ignoring case"
            }
    }

    private fun normalizeHost(host: String): String? = HostNormalizer.normalize(host)

    private fun String.containsUnsafeControl(): Boolean = codePoints().anyMatch { value ->
        Character.isISOControl(value) ||
            Character.getType(value) == Character.LINE_SEPARATOR.toInt() ||
            Character.getType(value) == Character.PARAGRAPH_SEPARATOR.toInt()
    }
}
