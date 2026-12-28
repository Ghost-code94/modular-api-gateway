package io.github.ghostcode94.gateway.embedded.ktor16

import io.github.ghostcode94.gateway.config.AuthConfig
import io.github.ghostcode94.gateway.config.GatewayConfig
import io.github.ghostcode94.gateway.config.ManagementConfig
import io.github.ghostcode94.gateway.config.ProviderConfig
import io.github.ghostcode94.gateway.config.RateLimitConfig
import io.github.ghostcode94.gateway.config.RouteConfig
import io.github.ghostcode94.gateway.config.RouteMatchConfig
import io.github.ghostcode94.gateway.config.RoutePoliciesConfig
import io.github.ghostcode94.gateway.config.RouteRateLimitPolicyConfig
import io.github.ghostcode94.gateway.config.RouteRateLimitUnavailableAction
import io.github.ghostcode94.gateway.config.ServiceConfig
import io.github.ghostcode94.gateway.config.UpstreamConfig
import io.github.ghostcode94.gateway.spi.AuthenticationProviderBinding
import io.github.ghostcode94.gateway.spi.AuthenticationProviderContext
import io.github.ghostcode94.gateway.spi.AuthenticationProviderFactory
import io.github.ghostcode94.gateway.spi.AuthenticationResult
import io.github.ghostcode94.gateway.spi.CredentialDisposition
import io.github.ghostcode94.gateway.spi.GatewayPluginProvider
import io.github.ghostcode94.gateway.spi.GatewaySpi
import io.github.ghostcode94.gateway.spi.Identity
import io.github.ghostcode94.gateway.spi.PluginDescriptor
import io.github.ghostcode94.gateway.spi.RateLimitDecision
import io.github.ghostcode94.gateway.spi.RateLimitProviderBinding
import io.github.ghostcode94.gateway.spi.RateLimitProviderContext
import io.github.ghostcode94.gateway.spi.RateLimitProviderFactory
import io.github.ghostcode94.gateway.spi.RateLimiter
import io.github.ghostcode94.gateway.spi.SecretReference
import io.github.ghostcode94.gateway.spi.SecretResolver
import io.github.ghostcode94.gateway.spi.SessionClearRequest
import io.github.ghostcode94.gateway.spi.SessionClearResult
import io.github.ghostcode94.gateway.spi.SessionIssueRequest
import io.github.ghostcode94.gateway.spi.SessionIssueResult
import io.github.ghostcode94.gateway.spi.SessionOperations
import io.github.ghostcode94.gateway.spi.SessionSubjectRevocationRequest
import io.github.ghostcode94.gateway.spi.SessionSubjectRevocationResult
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.url
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.application.call
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import io.ktor.websocket.send
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EmbeddedGatewayKtorTest {
    @Test
    fun `anonymous route proceeds in-process after admission`() {
        withRuntime(config()) { runtime ->
            testApplication {
                application {
                    installEmbeddedGateway(runtime)
                    routing {
                        get("/health") {
                            assertTrue(call.embeddedGatewayAdmitted())
                            call.respondText("ok")
                        }
                    }
                }
                val response = client.get("/health") {
                    header(HttpHeaders.Host, "api.example.test")
                }

                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("ok", response.bodyAsText())
                assertEquals("nosniff", response.headers["X-Content-Type-Options"])
            }
        }
    }

    @Test
    fun `protected route authenticates and exposes gateway identity`() {
        withRuntime(config()) { runtime ->
            testApplication {
                application {
                    installEmbeddedGateway(runtime)
                    routing {
                        get("/api/profile") {
                            assertEquals("protected-api", call.attributes[EmbeddedGatewayRouteKey])
                            assertNotNull(call.embeddedGatewayIdentity())
                            call.respondText("profile")
                        }
                    }
                }
                val missing = client.get("/api/profile") {
                    header(HttpHeaders.Host, "api.example.test")
                }
                val accepted = client.get("/api/profile") {
                    header(HttpHeaders.Host, "api.example.test")
                    header("X-API-Key", "test-secret")
                }

                assertEquals(HttpStatusCode.Unauthorized, missing.status)
                assertEquals(HttpStatusCode.OK, accepted.status)
                assertEquals("profile", accepted.bodyAsText())
            }
        }
    }

    @Test
    fun `route rate limit rejects before the application handler`() {
        val rateLimited = config().copy(
            rateLimit = RateLimitConfig(
                providers = mapOf("test-limit" to ProviderConfig(type = "test-rate-limit")),
            ),
            routes = config().routes.map { route ->
                if (route.id != "health") route else route.copy(
                    policies = route.policies.copy(
                        rateLimits = listOf(
                            RouteRateLimitPolicyConfig(
                                provider = "test-limit",
                                policyId = "health-ip",
                                limit = 1,
                                windowSeconds = 60,
                                onUnavailable = RouteRateLimitUnavailableAction.DENY,
                            ),
                        ),
                    ),
                )
            },
        )
        withRuntime(rateLimited, listOf(TestRateLimitPlugin)) { runtime ->
            testApplication {
                application {
                    installEmbeddedGateway(runtime)
                    routing {
                        get("/health") { error("rate-limited handler must not run") }
                    }
                }

                val response = client.get("/health") {
                    header(HttpHeaders.Host, "api.example.test")
                }

                assertEquals(HttpStatusCode.TooManyRequests, response.status)
                assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
                assertEquals("7", response.headers[HttpHeaders.RetryAfter])
                assertEquals("{\"error\":\"rate_limit_exceeded\"}", response.bodyAsText())
            }
        }
    }

    @Test
    fun `invalid session credential emits plugin cookie expirations before rejection`() {
        withRuntime(sessionConfig(), listOf(TestSessionPlugin)) { runtime ->
            testApplication {
                application {
                    installEmbeddedGateway(runtime)
                    routing {
                        get("/api/profile") {
                            call.respondText("profile")
                        }
                    }
                }
                val missing = client.get("/api/profile") {
                    header(HttpHeaders.Host, "api.example.test")
                }
                val invalid = client.get("/api/profile") {
                    header(HttpHeaders.Host, "api.example.test")
                    header(HttpHeaders.Cookie, "sid=stale")
                }

                assertEquals(HttpStatusCode.Unauthorized, missing.status)
                assertEquals(null, missing.headers[HttpHeaders.SetCookie])
                assertEquals(HttpStatusCode.Unauthorized, invalid.status)
                assertEquals("sid=; Path=/; Max-Age=0", invalid.headers[HttpHeaders.SetCookie])
            }
        }
    }

    @Test
    fun `readiness checks plugin health through embedded runtime`() {
        withRuntime(config()) { runtime ->
            testApplication {
                application {
                    installEmbeddedGateway(runtime)
                }
                val response = client.get("/ready") {
                    header(HttpHeaders.Host, "localhost")
                }

                assertEquals(HttpStatusCode.OK, response.status)
                assertEquals("{\"status\":\"UP\",\"checks\":0}", response.bodyAsText())
            }
        }
    }

    @Test
    fun `websocket admission enforces exact origin before API route`() {
        withRuntime(config()) { runtime ->
            testApplication {
                application {
                    install(ServerWebSockets)
                    installEmbeddedGateway(runtime)
                    routing {
                        webSocket("/ws") {
                            send("accepted")
                        }
                    }
                }
                val wsClient = createClient {
                    install(ClientWebSockets)
                }

                assertFailsWith<Exception> {
                    wsClient.webSocketSession {
                        url("ws://localhost/ws")
                        header(HttpHeaders.Host, "api.example.test")
                        header("X-API-Key", "test-secret")
                        header(HttpHeaders.Origin, "https://evil.example")
                    }
                }
                val accepted = wsClient.webSocketSession {
                    url("ws://localhost/ws")
                    header(HttpHeaders.Host, "api.example.test")
                    header("X-API-Key", "test-secret")
                    header(HttpHeaders.Origin, "https://app.example.test")
                }

                val frame = accepted.incoming.receive() as Frame.Text
                assertEquals("accepted", frame.readText())
                accepted.close()
            }
        }
    }

    private fun withRuntime(
        config: GatewayConfig,
        pluginProviders: Collection<GatewayPluginProvider> = emptyList(),
        block: (EmbeddedGatewayRuntime) -> Unit,
    ) {
        val runtime = EmbeddedGatewayRuntime.create(
            config = config,
            secretResolver = SecretResolver { reference ->
                when (reference) {
                    SecretReference("env://TEST_API_KEY") -> "test-secret".toCharArray()
                    else -> null
                }
            },
            pluginProviders = pluginProviders,
        )
        try {
            block(runtime)
        } finally {
            runtime.close()
        }
    }

    private fun config(): GatewayConfig = GatewayConfig(
        version = 1,
        service = ServiceConfig(name = "embedded-test"),
        management = ManagementConfig(hosts = setOf("localhost")),
        auth = AuthConfig(
            providers = mapOf(
                "api-key-auth" to ProviderConfig(
                    type = "api-key",
                    options = mapOf(
                        "header" to "X-API-Key",
                        "secretRef" to "env://TEST_API_KEY",
                        "subject" to "test-user",
                    ),
                ),
            ),
        ),
        routes = listOf(
            RouteConfig(
                id = "health",
                match = RouteMatchConfig(
                    hosts = setOf("api.example.test"),
                    pathPrefix = "/health",
                    methods = setOf("GET"),
                ),
                upstream = UpstreamConfig(url = "http://in-process"),
                policies = RoutePoliciesConfig(auth = "anonymous"),
            ),
            RouteConfig(
                id = "protected-websocket",
                match = RouteMatchConfig(
                    hosts = setOf("api.example.test"),
                    pathPrefix = "/ws",
                    methods = setOf("GET"),
                ),
                upstream = UpstreamConfig(
                    url = "http://in-process",
                    websocket = true,
                    websocketOrigins = setOf("https://app.example.test"),
                ),
                policies = RoutePoliciesConfig(auth = "api-key-auth"),
            ),
            RouteConfig(
                id = "protected-api",
                match = RouteMatchConfig(
                    hosts = setOf("api.example.test"),
                    pathPrefix = "/api",
                    methods = setOf("GET", "POST"),
                ),
                upstream = UpstreamConfig(url = "http://in-process"),
                policies = RoutePoliciesConfig(auth = "api-key-auth"),
            ),
        ),
    )

    private fun sessionConfig(): GatewayConfig = config().copy(
        auth = AuthConfig(
            providers = mapOf(
                "session-auth" to ProviderConfig(
                    type = "test-session",
                    options = mapOf("cookie" to "sid"),
                ),
            ),
        ),
        routes = listOf(
            RouteConfig(
                id = "protected-api",
                match = RouteMatchConfig(
                    hosts = setOf("api.example.test"),
                    pathPrefix = "/api",
                    methods = setOf("GET"),
                ),
                upstream = UpstreamConfig(url = "http://in-process"),
                policies = RoutePoliciesConfig(auth = "session-auth"),
            ),
        ),
    )

    private object TestSessionPlugin : GatewayPluginProvider {
        override val descriptor = PluginDescriptor(
            id = "test-session-plugin",
            version = "1.0.0",
            spiVersion = GatewaySpi.VERSION,
            providerTypes = setOf("test-session"),
        )

        override val authenticationProviderFactories: Collection<AuthenticationProviderFactory> =
            listOf(
                object : AuthenticationProviderFactory {
                    override val type = "test-session"

                    override fun validate(options: Map<String, String>): List<String> =
                        if (options["cookie"].isNullOrBlank()) listOf("cookie is required") else emptyList()

                    override fun create(context: AuthenticationProviderContext): AuthenticationProviderBinding {
                        val cookieName = context.options.getValue("cookie")
                        return AuthenticationProviderBinding(
                            authenticator = { request ->
                                val credential = request.headerValues(HttpHeaders.Cookie)
                                    .flatMap { it.split(';') }
                                    .map(String::trim)
                                    .firstOrNull { it.substringBefore('=') == cookieName }
                                    ?.substringAfter('=', "")
                                when (credential) {
                                    null -> AuthenticationResult.MissingCredentials
                                    "valid" -> AuthenticationResult.Authenticated(Identity("subject"))
                                    else -> AuthenticationResult.InvalidCredentials
                                }
                            },
                            credentialDisposition = CredentialDisposition(stripCookies = setOf(cookieName)),
                            sessionOperations = TestSessionOperations(cookieName),
                        )
                    }
                },
            )
    }

    private object TestRateLimitPlugin : GatewayPluginProvider {
        override val descriptor = PluginDescriptor(
            id = "test-rate-limit-plugin",
            version = "1.0.0",
            spiVersion = GatewaySpi.VERSION,
            providerTypes = emptySet(),
            rateLimitProviderTypes = setOf("test-rate-limit"),
        )

        override val authenticationProviderFactories: Collection<AuthenticationProviderFactory> = emptyList()

        override val rateLimitProviderFactories: Collection<RateLimitProviderFactory> = listOf(
            object : RateLimitProviderFactory {
                override val type = "test-rate-limit"

                override fun validate(options: Map<String, String>): List<String> = emptyList()

                override fun create(context: RateLimitProviderContext): RateLimitProviderBinding =
                    RateLimitProviderBinding(
                        limiter = RateLimiter { RateLimitDecision.Rejected(retryAfterSeconds = 7) },
                    )
            },
        )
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
}
