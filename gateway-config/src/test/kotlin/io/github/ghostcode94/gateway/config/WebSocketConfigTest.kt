package io.github.ghostcode94.gateway.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebSocketConfigTest {
    @Test
    fun `accepts an explicit GET websocket route with normalized origins`() {
        val config = gatewayConfig(
            upstream = UpstreamConfig(
                url = "https://upstream.example",
                websocket = true,
                websocketOrigins = setOf("https://app.example", "https://admin.example:8443"),
            ),
        )

        GatewayConfigValidator().validateBase(config)

        assertEquals(300_000, config.security.maxWebSocketConnectionMillis)
        assertEquals("https://app.example", WebSocketOriginNormalizer.normalize("HTTPS://APP.EXAMPLE:443"))
        assertEquals("http://app.example", WebSocketOriginNormalizer.normalize("http://app.example:80"))
    }

    @Test
    fun `rejects websocket routes with unsafe methods missing origins or invalid limits`() {
        val invalid = gatewayConfig(
            methods = setOf("GET", "POST"),
            upstream = UpstreamConfig(
                url = "http://upstream.example",
                websocket = true,
            ),
        ).copy(
            security = SecurityConfig(
                maxWebSocketFrameBytes = 16_777_217,
                webSocketFrameQueueCapacity = 0,
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validateBase(invalid)
        }

        assertTrue(error.message.orEmpty().contains("must declare only the GET method"))
        assertTrue(error.message.orEmpty().contains("must declare at least one websocket origin"))
        assertTrue(error.message.orEmpty().contains("maxWebSocketFrameBytes"))
        assertTrue(error.message.orEmpty().contains("webSocketFrameQueueCapacity"))
    }

    @Test
    fun `rejects origins on HTTP routes and malformed or equivalent duplicate origins`() {
        val httpRoute = gatewayConfig(
            upstream = UpstreamConfig(
                url = "http://upstream.example",
                websocketOrigins = setOf("https://app.example"),
            ),
        )
        val malformedRoute = gatewayConfig(
            upstream = UpstreamConfig(
                url = "http://upstream.example",
                websocket = true,
                websocketOrigins = setOf(
                    "https://app.example",
                    "HTTPS://APP.EXAMPLE:443",
                    "https://user@app.example",
                    "https://app.example/path",
                ),
                requestHeaders = mapOf("Origin" to "env://FORGED_ORIGIN"),
            ),
        )

        val httpError = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validateBase(httpRoute)
        }
        val malformedError = assertFailsWith<ConfigurationException> {
            GatewayConfigValidator().validateBase(malformedRoute)
        }

        assertTrue(httpError.message.orEmpty().contains("without enabling websocket"))
        assertTrue(malformedError.message.orEmpty().contains("without credentials, path, query, or fragment"))
        assertTrue(malformedError.message.orEmpty().contains("unique after normalization"))
        assertTrue(malformedError.message.orEmpty().contains("must preserve the validated Origin header"))
        assertNull(WebSocketOriginNormalizer.normalize("null"))
        assertNull(WebSocketOriginNormalizer.normalize("https://app.example/"))
        assertNull(WebSocketOriginNormalizer.normalize("https://app.example other"))
    }

    @Test
    fun `rejects websocket connection leases outside the bounded range`() {
        listOf(999L, 86_400_001L).forEach { invalidLease ->
            val invalid = gatewayConfig(
                upstream = UpstreamConfig(
                    url = "http://upstream.example",
                    websocket = true,
                    websocketOrigins = setOf("https://app.example"),
                ),
            ).copy(
                security = SecurityConfig(maxWebSocketConnectionMillis = invalidLease),
            )

            val error = assertFailsWith<ConfigurationException> {
                GatewayConfigValidator().validateBase(invalid)
            }

            assertTrue(error.message.orEmpty().contains("maxWebSocketConnectionMillis"))
        }
    }

    private fun gatewayConfig(
        methods: Set<String> = setOf("GET"),
        upstream: UpstreamConfig,
    ): GatewayConfig = GatewayConfig(
        version = 1,
        service = ServiceConfig("websocket-config-test"),
        routes = listOf(
            RouteConfig(
                id = "websocket-route",
                match = RouteMatchConfig(setOf("api.example"), "/ws", methods),
                upstream = upstream,
                policies = RoutePoliciesConfig("anonymous"),
            ),
        ),
    )
}
