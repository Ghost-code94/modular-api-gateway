package io.github.ghostcode94.gateway.config

import com.fasterxml.jackson.databind.exc.UnrecognizedPropertyException
import com.fasterxml.jackson.core.JsonProcessingException
import io.github.ghostcode94.gateway.spi.AuthenticationProviderBinding
import io.github.ghostcode94.gateway.spi.AuthenticationProviderContext
import io.github.ghostcode94.gateway.spi.AuthenticationProviderFactory
import io.github.ghostcode94.gateway.spi.RateLimitProviderBinding
import io.github.ghostcode94.gateway.spi.RateLimitProviderContext
import io.github.ghostcode94.gateway.spi.RateLimitProviderFactory
import io.github.ghostcode94.gateway.spi.RateLimitDecision
import io.github.ghostcode94.gateway.spi.RateLimiter
import java.nio.file.Files
import kotlin.io.path.createTempFile
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GatewayConfigLoaderTest {
    @Test
    fun `performs provider validation only after factories are discovered`() {
        val config = GatewayConfig(
            version = 1,
            service = ServiceConfig("test"),
            auth = AuthConfig(
                providers = mapOf(
                    "custom-auth" to ProviderConfig("custom-type", mapOf("required" to "")),
                ),
            ),
        )

        GatewayConfigValidator().validateBase(config)
        val factory = object : AuthenticationProviderFactory {
            override val type: String = "custom-type"

            override fun validate(options: Map<String, String>): List<String> =
                if (options["required"].isNullOrBlank()) listOf("requires options.required") else emptyList()

            override fun create(context: AuthenticationProviderContext): AuthenticationProviderBinding =
                error("creation is not part of configuration validation")
        }

        val error = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validate(config, listOf(factory))
        }

        assertTrue(error.message.orEmpty().contains("auth provider 'custom-auth' (custom-type)"))
        assertTrue(error.message.orEmpty().contains("requires options.required"))
    }

    @Test
    fun `performs rate limit provider validation only after factories are discovered`() {
        val config = GatewayConfig(
            version = 1,
            service = ServiceConfig("test"),
            rateLimit = RateLimitConfig(
                providers = mapOf(
                    "redis-limiter" to ProviderConfig("custom-limiter", mapOf("required" to "")),
                ),
            ),
        )

        GatewayConfigValidator().validateBase(config)
        val factory = object : RateLimitProviderFactory {
            override val type: String = "custom-limiter"

            override fun validate(options: Map<String, String>): List<String> =
                if (options["required"].isNullOrBlank()) listOf("requires options.required") else emptyList()

            override fun create(context: RateLimitProviderContext): RateLimitProviderBinding =
                RateLimitProviderBinding(limiter = RateLimiter { _ -> RateLimitDecision.Allowed() })
        }

        val error = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validate(
                config,
                providerFactories = emptyList(),
                rateLimitProviderFactories = listOf(factory)
            )
        }

        assertTrue(error.message.orEmpty().contains("rate limit provider 'redis-limiter' (custom-limiter)"))
        assertTrue(error.message.orEmpty().contains("requires options.required"))
    }

    @Test
    fun `validates pinned plugin artifact metadata and HTTPS sources`() {
        val invalid = GatewayConfig(
            version = 1,
            service = ServiceConfig("test"),
            plugins = PluginsConfig(
                directory = "plugins",
                artifacts = listOf(
                    PluginArtifactConfig(
                        id = "test-plugin",
                        file = "../plugin.jar",
                        sha256 = "ABC",
                        sourceUrl = "http://plugins.example.test/plugin.jar#fragment",
                    ),
                ),
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validateBase(invalid)
        }

        assertTrue(error.message.orEmpty().contains("single .jar filename"))
        assertTrue(error.message.orEmpty().contains("64 lowercase hexadecimal"))
        assertTrue(error.message.orEmpty().contains("absolute HTTPS URL"))
    }

    @Test
    fun `redirect hosts are explicit validated artifact policy`() {
        val valid = GatewayConfig(
            version = 1,
            service = ServiceConfig("test"),
            plugins = PluginsConfig(
                artifacts = listOf(
                    PluginArtifactConfig(
                        id = "test-plugin",
                        file = "test-plugin.jar",
                        sha256 = "0".repeat(64),
                        sourceUrl = "https://github.com/example/plugin/releases/download/v1/plugin.jar",
                        allowedRedirectHosts = setOf("release-assets.githubusercontent.com"),
                    ),
                ),
            ),
        )

        GatewayConfigValidator().validateBase(valid)

        val withoutSource = valid.copy(
            plugins = PluginsConfig(
                artifacts = listOf(
                    valid.plugins.artifacts.single().copy(sourceUrl = null),
                ),
            ),
        )
        val missingSourceError = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validateBase(withoutSource)
        }
        assertTrue(missingSourceError.message.orEmpty().contains("allowedRedirectHosts requires sourceUrl"))

        val invalidHost = valid.copy(
            plugins = PluginsConfig(
                artifacts = listOf(
                    valid.plugins.artifacts.single().copy(
                        allowedRedirectHosts = setOf("https://release-assets.githubusercontent.com"),
                    ),
                ),
            ),
        )
        val invalidHostError = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validateBase(invalidHost)
        }
        assertTrue(invalidHostError.message.orEmpty().contains("allowed redirect host"))
    }

    @Test
    fun `loads immutable secret referenced basic authentication for a plugin artifact`() {
        val path = createTempFile(suffix = ".yaml")
        path.writeText(
            """
            version: 1
            service:
              name: authenticated-plugin-test
            plugins:
              artifacts:
                - id: private-plugin
                  file: private-plugin-1.0.0.jar
                  sha256: ${"0".repeat(64)}
                  sourceUrl: https://packages.example.test/private-plugin-1.0.0.jar
                  basicAuth:
                    username: package-reader
                    passwordRef: env://PACKAGE_TOKEN
            """.trimIndent(),
        )

        val artifact = GatewayConfigLoader(emptyMap()).load(path).plugins.artifacts.single()

        assertEquals(
            PluginArtifactBasicAuthConfig(
                username = "package-reader",
                passwordRef = "env://PACKAGE_TOKEN",
            ),
            artifact.basicAuth,
        )
        Files.deleteIfExists(path)
    }

    @Test
    fun `validates plugin artifact basic authentication independently of secret resolution`() {
        val validArtifact = PluginArtifactConfig(
            id = "private-plugin",
            file = "private-plugin.jar",
            sha256 = "0".repeat(64),
            sourceUrl = "https://packages.example.test/private-plugin.jar",
            basicAuth = PluginArtifactBasicAuthConfig(
                username = "package-reader",
                passwordRef = "env://PACKAGE_TOKEN",
            ),
        )
        GatewayConfigValidator().validateBase(
            GatewayConfig(
                version = 1,
                service = ServiceConfig("test"),
                plugins = PluginsConfig(artifacts = listOf(validArtifact)),
            ),
        )

        val invalidArtifacts = listOf(
            validArtifact.copy(sourceUrl = null),
            validArtifact.copy(
                basicAuth = validArtifact.basicAuth?.copy(username = ""),
            ),
            validArtifact.copy(
                basicAuth = validArtifact.basicAuth?.copy(username = "package:reader"),
            ),
            validArtifact.copy(
                basicAuth = validArtifact.basicAuth?.copy(username = "package\nreader"),
            ),
            validArtifact.copy(
                basicAuth = validArtifact.basicAuth?.copy(passwordRef = " \t"),
            ),
            validArtifact.copy(
                basicAuth = validArtifact.basicAuth?.copy(passwordRef = "env://PACKAGE\rTOKEN"),
            ),
        )

        invalidArtifacts.forEach { artifact ->
            assertFailsWith<ConfigurationException> {
                GatewayConfigValidator().validateBase(
                    GatewayConfig(
                        version = 1,
                        service = ServiceConfig("test"),
                        plugins = PluginsConfig(artifacts = listOf(artifact)),
                    ),
                )
            }
        }

        val withoutSourceError = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validateBase(
                GatewayConfig(
                    version = 1,
                    service = ServiceConfig("test"),
                    plugins = PluginsConfig(artifacts = listOf(invalidArtifacts.first())),
                ),
            )
        }
        assertTrue(withoutSourceError.message.orEmpty().contains("basicAuth requires sourceUrl"))
    }

    @Test
    fun `loads strict yaml and applies supported environment overrides`() {
        val path = createTempFile(suffix = ".yaml")
        path.writeText(validYaml)

        val config = GatewayConfigLoader(
            mapOf(
                "GATEWAY_ENVIRONMENT" to "test",
                "GATEWAY_BIND_HOST" to "127.0.0.1",
                "GATEWAY_PORT" to "9090",
            ),
        ).load(path)

        assertEquals("test", config.service.environment)
        assertEquals("127.0.0.1", config.server.host)
        assertEquals(9090, config.server.port)
        assertEquals("anonymous", config.routes.single().policies.auth)
        Files.deleteIfExists(path)
    }

    @Test
    fun `rejects unknown yaml properties`() {
        val path = createTempFile(suffix = ".yaml")
        path.writeText(validYaml.replace("  environment: local", "  environment: local\n  surprise: true"))

        assertFailsWith<UnrecognizedPropertyException> {
            GatewayConfigLoader(emptyMap()).load(path)
        }
        Files.deleteIfExists(path)
    }

    @Test
    fun `rejects duplicate yaml properties`() {
        val path = createTempFile(suffix = ".yaml")
        path.writeText(validYaml.replace("  name: example-gateway", "  name: example-gateway\n  name: shadow"))

        assertFailsWith<JsonProcessingException> {
            GatewayConfigLoader(emptyMap()).load(path)
        }
        Files.deleteIfExists(path)
    }

    @Test
    fun `rejects duplicate access and provider properties at every nesting level`() {
        val documents = listOf(
            validYaml + "\nversion: 1",
            validYaml.replace("      auth: anonymous", "      auth: anonymous\n      auth: anonymous"),
            validYaml.replace(
                "management:\n  hosts: [localhost]",
                """management:
                  hosts: [localhost]
                security:
                  responseHeaders:
                    X-Test: one
                    X-Test: two""".trimIndent(),
            ),
            validYaml.replace(
                "routes:",
                """auth:
                  providers:
                    test-key:
                      type: api-key
                      options:
                        header: X-API-Key
                        header: X-Other-Key
                        secretRef: env://KEY
                routes:""".trimIndent(),
            ),
        )

        documents.forEach { document ->
            val path = createTempFile(suffix = ".yaml")
            path.writeText(document)
            assertFailsWith<JsonProcessingException>(path.toString()) {
                GatewayConfigLoader(emptyMap()).load(path)
            }
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun `rejects a malformed port override instead of silently ignoring it`() {
        val path = createTempFile(suffix = ".yaml")
        path.writeText(validYaml)

        val error = assertFailsWith<ConfigurationException> {
            GatewayConfigLoader(mapOf("GATEWAY_PORT" to "not-a-port")).load(path)
        }

        assertEquals(listOf("GATEWAY_PORT must be an integer"), error.errors)
        Files.deleteIfExists(path)
    }

    @Test
    fun `reports all structural validation errors before startup`() {
        val invalid = GatewayConfig(
            version = 2,
            service = ServiceConfig(name = ""),
            server = ServerConfig(port = 70_000),
            routes = listOf(
                route(id = "Bad Id", auth = "missing"),
                route(id = "Bad Id", auth = "missing"),
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validate(invalid)
        }

        assertTrue(error.errors.size >= 5)
        assertTrue(error.message.orEmpty().contains("version must be 1"))
        assertTrue(error.message.orEmpty().contains("unknown auth provider"))
    }

    @Test
    fun `validates external scheme and trusted proxy client address header`() {
        val invalid = GatewayConfig(
            version = 1,
            service = ServiceConfig("test"),
            server = ServerConfig(
                externalScheme = "ftp",
                trustedProxyClientIpHeader = "Cookie",
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validateBase(invalid)
        }

        assertTrue(error.message.orEmpty().contains("externalScheme must be http or https"))
        assertTrue(error.message.orEmpty().contains("must not reuse a protocol or credential header"))
    }

    @Test
    fun `rejects runtime-managed and malformed header configuration`() {
        val invalid = GatewayConfig(
            version = 1,
            service = ServiceConfig("test\nservice", "test\renvironment"),
            security = SecurityConfig(
                responseHeaders = mapOf(
                    "Content-Length" to "1",
                    "X-Request-ID" to "static-id",
                    "X-Test-Header" to "one",
                    "x-test-header" to "two",
                    "bad header" to "x",
                ),
            ),
            auth = AuthConfig(
                providers = mapOf(
                    "api-key" to ProviderConfig(
                        type = "api-key",
                        options = mapOf(
                            "header" to "X-Forwarded-Client",
                            "secretRef" to "env://KEY",
                            "subject" to "",
                            "typo" to "value",
                        ),
                    ),
                    "anonymous" to ProviderConfig(
                        type = "api-key",
                        options = mapOf("header" to "X-API-Key", "secretRef" to "env://KEY"),
                    ),
                ),
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validate(invalid)
        }

        assertTrue(error.message.orEmpty().contains("managed by the gateway runtime"))
        assertTrue(error.message.orEmpty().contains("not a valid HTTP header name"))
        assertTrue(error.message.orEmpty().contains("'anonymous' is reserved for public access"))
        assertTrue(error.message.orEmpty().contains("configured more than once ignoring case"))
        assertTrue(error.message.orEmpty().contains("service.name must be a single-line value"))
        assertTrue(error.message.orEmpty().contains("service.environment must be a single-line value"))
    }

    @Test
    fun `detects route conflicts after international hostname canonicalization`() {
        val config = GatewayConfig(
            version = 1,
            service = ServiceConfig("test"),
            routes = listOf(
                route(id = "unicode-route", auth = "anonymous").copy(
                    match = RouteMatchConfig(setOf("tést.example"), "/api", setOf("GET")),
                ),
                route(id = "ascii-route", auth = "anonymous").copy(
                    match = RouteMatchConfig(setOf("xn--tst-bma.example"), "/api", setOf("GET")),
                ),
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validate(config)
        }

        assertTrue(error.message.orEmpty().contains("same host/path/method match"))
    }

    @Test
    fun `rejects noncanonical route templates and invalid upstream ports`() {
        val invalid = GatewayConfig(
            version = 1,
            service = ServiceConfig("test"),
            management = ManagementConfig(livePath = "/health/{id}", readyPath = "/ready/*"),
            routes = listOf(
                route(id = "trailing-route", auth = "anonymous").copy(
                    match = RouteMatchConfig(setOf("api.local"), "/api/", setOf("GET")),
                    upstream = UpstreamConfig("http://upstream.local:65536"),
                ),
                route(id = "escaped-route", auth = "anonymous").copy(
                    match = RouteMatchConfig(setOf("api.local"), "/%61dmin", setOf("POST")),
                    upstream = UpstreamConfig("http://upstream.local:0"),
                ),
                route(id = "encoded-upstream", auth = "anonymous").copy(
                    match = RouteMatchConfig(setOf("api.local"), "/encoded", setOf("PUT")),
                    upstream = UpstreamConfig("http://upstream.local/base%2Ftenant/%2e%2e"),
                ),
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validate(invalid)
        }

        assertTrue(error.message.orEmpty().contains("must be a literal path"))
        assertTrue(error.message.orEmpty().contains("must not end with '/'"))
        assertTrue(error.message.orEmpty().contains("must be canonical"))
        assertTrue(error.message.orEmpty().contains("absolute http(s) URL"))
        assertTrue(error.message.orEmpty().contains("upstream.url path must be canonical"))
    }

    @Test
    fun `rejects an explicit empty upstream port`() {
        val invalid = GatewayConfig(
            version = 1,
            service = ServiceConfig("test"),
            routes = listOf(
                route(id = "empty-port", auth = "anonymous").copy(
                    upstream = UpstreamConfig("http://upstream.local:/base"),
                ),
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validate(invalid)
        }

        assertTrue(error.message.orEmpty().contains("absolute http(s) URL"))
    }

    @Test
    fun `loads and validates route rate-limit policies`() {
        val file = createTempFile(suffix = ".yaml")
        file.writeText(
            """
            version: 1
            service:
              name: rate-limit-test
            management:
              hosts: [localhost]
            rateLimit:
              providers:
                redis-limiter:
                  type: redis-limit
            routes:
              - id: login-route
                match:
                  hosts: [api.local]
                  pathPrefix: /login
                  methods: [POST]
                upstream:
                  url: http://upstream.local
                policies:
                  auth: anonymous
                  rateLimits:
                    - provider: redis-limiter
                      policyId: login-ip
                      subject: client-address
                      limit: 5
                      windowSeconds: 10
                      onUnavailable: allow
            """.trimIndent(),
        )

        val loaded = GatewayConfigLoader(emptyMap()).load(file)
        val policy = loaded.routes.single().policies.rateLimits.single()

        assertEquals("redis-limiter", policy.provider)
        assertEquals(RouteRateLimitSubject.CLIENT_ADDRESS, policy.subject)
        assertEquals(RouteRateLimitUnavailableAction.ALLOW, policy.onUnavailable)
    }

    @Test
    fun `rejects unsafe route rate-limit policy configuration`() {
        val invalid = GatewayConfig(
            version = 1,
            service = ServiceConfig("test"),
            routes = listOf(
                route(id = "public-api", auth = "anonymous").copy(
                    policies = RoutePoliciesConfig(
                        auth = "anonymous",
                        rateLimits = listOf(
                            RouteRateLimitPolicyConfig(
                                provider = "missing",
                                policyId = "login-ip",
                                subject = RouteRateLimitSubject.IDENTITY_SUBJECT,
                                limit = 0,
                                windowSeconds = 0,
                            ),
                        ),
                    ),
                ),
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validateBase(invalid)
        }

        assertTrue(error.message.orEmpty().contains("references unknown provider 'missing'"))
        assertTrue(error.message.orEmpty().contains("limit must be between"))
        assertTrue(error.message.orEmpty().contains("windowSeconds must be between"))
        assertTrue(error.message.orEmpty().contains("requires authenticated identity"))
    }

    private fun route(id: String, auth: String) = RouteConfig(
        id = id,
        match = RouteMatchConfig(setOf("api.local"), "/api", setOf("GET")),
        upstream = UpstreamConfig("http://upstream.local"),
        policies = RoutePoliciesConfig(auth),
    )

    private companion object {
        val validYaml = """
            version: 1
            service:
              name: example-gateway
              environment: local
            management:
              hosts: [localhost]
            routes:
              - id: example-route
                match:
                  hosts: [api.local]
                  pathPrefix: /api
                  methods: [GET, POST]
                upstream:
                  url: http://upstream.local:9000
                  stripPrefix: true
                policies:
                  auth: anonymous
        """.trimIndent()
    }
}
