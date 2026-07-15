package io.github.ghostcode94.gateway.embedded.ktor16

import io.github.ghostcode94.gateway.config.AuthConfig
import io.github.ghostcode94.gateway.config.GatewayConfig
import io.github.ghostcode94.gateway.config.ManagementConfig
import io.github.ghostcode94.gateway.config.ProviderConfig
import io.github.ghostcode94.gateway.config.RouteConfig
import io.github.ghostcode94.gateway.config.RouteMatchConfig
import io.github.ghostcode94.gateway.config.RoutePoliciesConfig
import io.github.ghostcode94.gateway.config.ServiceConfig
import io.github.ghostcode94.gateway.config.UpstreamConfig
import io.github.ghostcode94.gateway.spi.SecretReference
import io.github.ghostcode94.gateway.spi.SecretResolver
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

    private fun withRuntime(config: GatewayConfig, block: (EmbeddedGatewayRuntime) -> Unit) {
        val runtime = EmbeddedGatewayRuntime.create(
            config = config,
            secretResolver = SecretResolver { reference ->
                when (reference) {
                    SecretReference("env://TEST_API_KEY") -> "test-secret".toCharArray()
                    else -> null
                }
            },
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
}
