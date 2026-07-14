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
import io.ktor.application.call
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.response.respondText
import io.ktor.routing.get
import io.ktor.routing.routing
import io.ktor.server.testing.handleRequest
import io.ktor.server.testing.withTestApplication
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class EmbeddedGatewayKtorTest {
    @Test
    fun `anonymous route proceeds in-process after admission`() {
        withRuntime(config()) { runtime ->
            withTestApplication({
                installEmbeddedGateway(runtime)
                routing {
                    get("/health") {
                        assertTrue(call.embeddedGatewayAdmitted())
                        call.respondText("ok")
                    }
                }
            }) {
                val response = handleRequest(HttpMethod.Get, "/health") {
                    addHeader(HttpHeaders.Host, "api.example.test")
                }.response

                assertEquals(HttpStatusCode.OK, response.status())
                assertEquals("ok", response.content)
                assertEquals("nosniff", response.headers["X-Content-Type-Options"])
            }
        }
    }

    @Test
    fun `protected route authenticates and exposes gateway identity`() {
        withRuntime(config()) { runtime ->
            withTestApplication({
                installEmbeddedGateway(runtime)
                routing {
                    get("/api/profile") {
                        assertEquals("protected-api", call.attributes[EmbeddedGatewayRouteKey])
                        assertNotNull(call.embeddedGatewayIdentity())
                        call.respondText("profile")
                    }
                }
            }) {
                val missing = handleRequest(HttpMethod.Get, "/api/profile") {
                    addHeader(HttpHeaders.Host, "api.example.test")
                }.response
                val accepted = handleRequest(HttpMethod.Get, "/api/profile") {
                    addHeader(HttpHeaders.Host, "api.example.test")
                    addHeader("X-API-Key", "test-secret")
                }.response

                assertEquals(HttpStatusCode.Unauthorized, missing.status())
                assertEquals(HttpStatusCode.OK, accepted.status())
                assertEquals("profile", accepted.content)
            }
        }
    }

    @Test
    fun `readiness checks plugin health through embedded runtime`() {
        withRuntime(config()) { runtime ->
            withTestApplication({
                installEmbeddedGateway(runtime)
            }) {
                val response = handleRequest(HttpMethod.Get, "/ready") {
                    addHeader(HttpHeaders.Host, "localhost")
                }.response

                assertEquals(HttpStatusCode.OK, response.status())
                assertEquals("{\"status\":\"UP\",\"checks\":0}", response.content)
            }
        }
    }

    @Test
    fun `websocket admission enforces exact origin before API route`() {
        withRuntime(config()) { runtime ->
            withTestApplication({
                installEmbeddedGateway(runtime)
                routing {
                    get("/ws") { call.respondText("accepted") }
                }
            }) {
                val wrongOrigin = handleRequest(HttpMethod.Get, "/ws") {
                    addHeader(HttpHeaders.Host, "api.example.test")
                    addHeader("X-API-Key", "test-secret")
                    addHeader(HttpHeaders.Upgrade, "websocket")
                    addHeader(HttpHeaders.Connection, "Upgrade")
                    addHeader(HttpHeaders.Origin, "https://evil.example")
                }.response
                val accepted = handleRequest(HttpMethod.Get, "/ws") {
                    addHeader(HttpHeaders.Host, "api.example.test")
                    addHeader("X-API-Key", "test-secret")
                    addHeader(HttpHeaders.Upgrade, "websocket")
                    addHeader(HttpHeaders.Connection, "Upgrade")
                    addHeader(HttpHeaders.Origin, "https://app.example.test")
                }.response

                assertEquals(HttpStatusCode.Forbidden, wrongOrigin.status())
                assertEquals(HttpStatusCode.OK, accepted.status())
                assertEquals("accepted", accepted.content)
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
