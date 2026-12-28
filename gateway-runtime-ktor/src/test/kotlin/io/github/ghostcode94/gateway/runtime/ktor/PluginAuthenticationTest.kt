package io.github.ghostcode94.gateway.runtime.ktor

import io.github.ghostcode94.gateway.config.AuthConfig
import io.github.ghostcode94.gateway.config.ConfigurationException
import io.github.ghostcode94.gateway.config.GatewayConfig
import io.github.ghostcode94.gateway.config.ProviderConfig
import io.github.ghostcode94.gateway.config.RouteConfig
import io.github.ghostcode94.gateway.config.RouteMatchConfig
import io.github.ghostcode94.gateway.config.RoutePoliciesConfig
import io.github.ghostcode94.gateway.config.ServiceConfig
import io.github.ghostcode94.gateway.config.UpstreamConfig
import io.github.ghostcode94.gateway.spi.AuthenticationProviderBinding
import io.github.ghostcode94.gateway.spi.AuthenticationProviderContext
import io.github.ghostcode94.gateway.spi.AuthenticationProviderFactory
import io.github.ghostcode94.gateway.spi.AuthenticationResult
import io.github.ghostcode94.gateway.spi.CredentialDisposition
import io.github.ghostcode94.gateway.spi.GatewayPluginProvider
import io.github.ghostcode94.gateway.spi.GatewaySpi
import io.github.ghostcode94.gateway.spi.HealthContributor
import io.github.ghostcode94.gateway.spi.HealthResult
import io.github.ghostcode94.gateway.spi.HealthStatus
import io.github.ghostcode94.gateway.spi.Identity
import io.github.ghostcode94.gateway.spi.PluginDescriptor
import io.github.ghostcode94.gateway.spi.SecretResolver
import io.github.ghostcode94.gateway.spi.SessionClearRequest
import io.github.ghostcode94.gateway.spi.SessionClearResult
import io.github.ghostcode94.gateway.spi.SessionIssueRequest
import io.github.ghostcode94.gateway.spi.SessionIssueResult
import io.github.ghostcode94.gateway.spi.SessionOperations
import io.github.ghostcode94.gateway.spi.SessionSubjectRevocationRequest
import io.github.ghostcode94.gateway.spi.SessionSubjectRevocationResult
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.testing.testApplication
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class PluginAuthenticationTest {
    @Test
    fun `plugin authentication preserves identity and applies generic credential and upstream header policy`() =
        testApplication {
            val moduleStarts = AtomicInteger()
            val moduleCloses = AtomicInteger()
            val bindingCloses = AtomicInteger()
            val plugin = TestPlugin(moduleStarts, moduleCloses, bindingCloses)
            val injectedSecret = "upstream-only-value".toCharArray()
            var upstreamCookie: String? = null
            var upstreamProof: String? = null
            val transport = HttpClient(MockEngine { request ->
                upstreamCookie = request.headers[HttpHeaders.Cookie]
                upstreamProof = request.headers["X-Upstream-Proof"]
                respond("ok")
            }) {
                expectSuccess = false
                install(HttpTimeout)
            }
            val runtime = GatewayRuntime.create(
                config = pluginConfig(),
                secretResolver = SecretResolver { reference ->
                    if (reference.value == "test://upstream-proof") injectedSecret else null
                },
                httpClient = transport,
                pluginProviders = listOf(plugin),
            )
            var observedIdentity: Identity? = null
            application {
                intercept(ApplicationCallPipeline.Monitoring) {
                    proceed()
                    observedIdentity = context.gatewayIdentity()
                }
                installGateway(runtime)
            }

            val missing = client.get("/api") { header(HttpHeaders.Host, HOST) }
            assertEquals(HttpStatusCode.Unauthorized, missing.status)
            assertNull(missing.headers[HttpHeaders.WWWAuthenticate])
            assertNull(missing.headers[HttpHeaders.SetCookie])

            val invalid = client.get("/api") {
                header(HttpHeaders.Host, HOST)
                header(HttpHeaders.Cookie, "edge_token=stale")
            }
            assertEquals(HttpStatusCode.Unauthorized, invalid.status)
            assertEquals("edge_token=; Path=/; Max-Age=0", invalid.headers[HttpHeaders.SetCookie])

            val forbidden = client.post("/api") {
                header(HttpHeaders.Host, HOST)
                header(HttpHeaders.Cookie, "edge_token=valid")
            }
            assertEquals(HttpStatusCode.Forbidden, forbidden.status)
            assertEquals("{\"error\":\"authentication_forbidden\"}", forbidden.bodyAsText())

            val allowed = client.get("/api") {
                header(HttpHeaders.Host, HOST)
                header(HttpHeaders.Cookie, "edge_token=valid; theme=dark; EDGE_TOKEN=other")
                header("X-Upstream-Proof", "attacker-controlled")
            }
            assertEquals(HttpStatusCode.OK, allowed.status)
            assertEquals("plugin-subject", observedIdentity?.subject)
            assertEquals("theme=dark; EDGE_TOKEN=other", upstreamCookie)
            assertEquals("upstream-only-value", upstreamProof)
            assertEquals(1, moduleStarts.get())

            runtime.close()
            runtime.close()
            transport.close()
            assertEquals(1, bindingCloses.get())
            assertEquals(1, moduleCloses.get())
            assertContentEquals(CharArray(injectedSecret.size), injectedSecret)
    }

    @Test
    fun `configured provider without a referencing route stays inactive`() = testApplication {
        val starts = AtomicInteger()
        val closes = AtomicInteger()
        val creates = AtomicInteger()
        val healthChecks = AtomicInteger()
        val plugin = InactivePlugin(starts, closes, creates, healthChecks)
        val transport = HttpClient(MockEngine { respond("unused") }) {
            expectSuccess = false
            install(HttpTimeout)
        }
        val runtime = GatewayRuntime.create(
            config = GatewayConfig(
                version = 1,
                service = ServiceConfig("inactive-plugin-test"),
                auth = AuthConfig(
                    providers = mapOf(
                        "unused-auth" to ProviderConfig(type = "inactive-cookie"),
                    ),
                ),
            ),
            httpClient = transport,
            pluginProviders = listOf(plugin),
        )
        application { installGateway(runtime) }

        val ready = client.get("/ready") { header(HttpHeaders.Host, "localhost") }
        assertEquals(HttpStatusCode.OK, ready.status)
        assertEquals(0, starts.get())
        assertEquals(0, creates.get())
        assertEquals(0, healthChecks.get())

        runtime.close()
        transport.close()
        assertEquals(1, closes.get())
    }

    @Test
    fun `runtime closes every discovered plugin exactly once when active startup fails`() {
        val first = LifecyclePlugin("first-plugin")
        val failing = LifecyclePlugin("failing-plugin", failStart = true)
        val neverStarted = LifecyclePlugin("later-plugin")

        assertFailsWith<IllegalStateException> {
            GatewayRuntime.create(
                config = lifecycleConfig(),
                pluginProviders = listOf(first, failing, neverStarted),
            )
        }

        assertEquals(1, first.starts.get())
        assertEquals(1, failing.starts.get())
        assertEquals(0, neverStarted.starts.get())
        assertEquals(1, first.closes.get())
        assertEquals(1, failing.closes.get())
        assertEquals(1, neverStarted.closes.get())
    }

    @Test
    fun `runtime closes an incompatible plugin before any lifecycle starts`() {
        val incompatible = LifecyclePlugin("old-plugin", spiVersion = GatewaySpi.VERSION + 1)

        assertFailsWith<ConfigurationException> {
            GatewayRuntime.create(
                config = GatewayConfig(version = 1, service = ServiceConfig("test")),
                pluginProviders = listOf(incompatible),
            )
        }

        assertEquals(0, incompatible.starts.get())
        assertEquals(1, incompatible.closes.get())
    }

    private fun pluginConfig() = GatewayConfig(
        version = 1,
        service = ServiceConfig("plugin-test"),
        auth = AuthConfig(
            providers = mapOf(
                "edge-auth" to ProviderConfig(
                    type = "test-cookie",
                    options = mapOf("cookie" to "edge_token"),
                ),
            ),
        ),
        routes = listOf(
            RouteConfig(
                id = "api-route",
                match = RouteMatchConfig(setOf(HOST), "/api", setOf("GET", "POST")),
                upstream = UpstreamConfig(
                    url = "https://upstream.example",
                    requestHeaders = mapOf("X-Upstream-Proof" to "test://upstream-proof"),
                ),
                policies = RoutePoliciesConfig(auth = "edge-auth"),
            ),
        ),
    )

    private fun lifecycleConfig(): GatewayConfig {
        val ids = listOf("first-plugin", "failing-plugin", "later-plugin")
        return GatewayConfig(
            version = 1,
            service = ServiceConfig("lifecycle-test"),
            auth = AuthConfig(
                providers = ids.associateWith { ProviderConfig(type = "$it-auth") },
            ),
            routes = ids.mapIndexed { index, id ->
                RouteConfig(
                    id = "$id-route",
                    match = RouteMatchConfig(setOf(HOST), "/route-$index", setOf("GET")),
                    upstream = UpstreamConfig("https://upstream.example"),
                    policies = RoutePoliciesConfig(auth = id),
                )
            },
        )
    }

    private class TestPlugin(
        private val starts: AtomicInteger,
        private val closes: AtomicInteger,
        private val bindingCloses: AtomicInteger,
    ) : GatewayPluginProvider {
        override val descriptor = PluginDescriptor(
            id = "test-plugin",
            version = "1.0.0",
            spiVersion = GatewaySpi.VERSION,
            providerTypes = setOf("test-cookie"),
        )
        override val authenticationProviderFactories = listOf(
            object : AuthenticationProviderFactory {
                override val type: String = "test-cookie"

                override fun validate(options: Map<String, String>): List<String> =
                    if (options.keys == setOf("cookie") && !options["cookie"].isNullOrBlank()) {
                        emptyList()
                    } else {
                        listOf("requires only options.cookie")
                    }

                override fun create(context: AuthenticationProviderContext): AuthenticationProviderBinding {
                    val cookieName = context.options.getValue("cookie")
                    return AuthenticationProviderBinding(
                        authenticator = { request ->
                            val credential = request.headerValues(HttpHeaders.Cookie)
                                .flatMap { it.split(';') }
                                .map(String::trim)
                                .firstOrNull { it.substringBefore('=') == cookieName }
                                ?.substringAfter('=', "")
                            when {
                                credential == null -> AuthenticationResult.MissingCredentials
                                credential != "valid" -> AuthenticationResult.InvalidCredentials
                                request.method == "POST" -> AuthenticationResult.Forbidden("request_proof_invalid")
                                else -> AuthenticationResult.Authenticated(Identity("plugin-subject"))
                            }
                        },
                        challenge = null,
                        credentialDisposition = CredentialDisposition(stripCookies = setOf(cookieName)),
                        sessionOperations = TestSessionOperations(cookieName),
                        closeable = AutoCloseable { bindingCloses.incrementAndGet() },
                    )
                }
            },
        )

        override fun start() {
            starts.incrementAndGet()
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private class TestSessionOperations(private val cookieName: String) : SessionOperations {
        override suspend fun issue(request: SessionIssueRequest): SessionIssueResult =
            SessionIssueResult.Unavailable("not_used")

        override suspend fun clear(request: SessionClearRequest): SessionClearResult =
            SessionClearResult.Missing(expireCookies())

        override suspend fun revokeSubject(
            request: SessionSubjectRevocationRequest,
        ): SessionSubjectRevocationResult = SessionSubjectRevocationResult.Revoked

        override fun expireCookies(): List<String> =
            listOf("$cookieName=; Path=/; Max-Age=0")
    }

    private class LifecyclePlugin(
        id: String,
        private val failStart: Boolean = false,
        spiVersion: Int = GatewaySpi.VERSION,
    ) : GatewayPluginProvider {
        val starts = AtomicInteger()
        val closes = AtomicInteger()
        private val type = "$id-auth"
        override val descriptor = PluginDescriptor(id, "1.0.0", spiVersion, setOf(type))
        override val authenticationProviderFactories: Collection<AuthenticationProviderFactory> = listOf(
            object : AuthenticationProviderFactory {
                override val type: String = this@LifecyclePlugin.type

                override fun validate(options: Map<String, String>): List<String> = emptyList()

                override fun create(context: AuthenticationProviderContext): AuthenticationProviderBinding =
                    AuthenticationProviderBinding(authenticator = { AuthenticationResult.MissingCredentials })
            },
        )

        override fun start() {
            starts.incrementAndGet()
            if (failStart) error("startup failed")
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private class InactivePlugin(
        private val starts: AtomicInteger,
        private val closes: AtomicInteger,
        private val creates: AtomicInteger,
        private val healthChecks: AtomicInteger,
    ) : GatewayPluginProvider {
        override val descriptor = PluginDescriptor(
            id = "inactive-plugin",
            version = "1.0.0",
            spiVersion = GatewaySpi.VERSION,
            providerTypes = setOf("inactive-cookie"),
        )
        override val authenticationProviderFactories = listOf(
            object : AuthenticationProviderFactory {
                override val type = "inactive-cookie"

                override fun validate(options: Map<String, String>): List<String> = emptyList()

                override fun create(context: AuthenticationProviderContext): AuthenticationProviderBinding {
                    creates.incrementAndGet()
                    return AuthenticationProviderBinding(
                        authenticator = { AuthenticationResult.MissingCredentials },
                    )
                }
            },
        )
        override val healthContributors = listOf(
            object : HealthContributor {
                override val id = "inactive-plugin-health"

                override suspend fun check(): HealthResult {
                    healthChecks.incrementAndGet()
                    return HealthResult(HealthStatus.DOWN, "must_not_run")
                }
            },
        )

        override fun start() {
            starts.incrementAndGet()
        }

        override fun close() {
            closes.incrementAndGet()
        }
    }

    private companion object {
        const val HOST = "api.example.test"
    }
}
