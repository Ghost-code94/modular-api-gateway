package io.github.ghostcode94.gateway.runtime.ktor

import io.github.ghostcode94.gateway.config.AuthConfig
import io.github.ghostcode94.gateway.config.GatewayConfig
import io.github.ghostcode94.gateway.config.ProviderConfig
import io.github.ghostcode94.gateway.config.RouteConfig
import io.github.ghostcode94.gateway.config.RouteMatchConfig
import io.github.ghostcode94.gateway.config.RoutePoliciesConfig
import io.github.ghostcode94.gateway.config.SecurityConfig
import io.github.ghostcode94.gateway.config.ServerConfig
import io.github.ghostcode94.gateway.config.ServiceConfig
import io.github.ghostcode94.gateway.config.UpstreamConfig
import io.github.ghostcode94.gateway.spi.SecretResolver
import io.ktor.client.HttpClient
import io.ktor.client.engine.cio.CIO
import io.ktor.client.plugins.websocket.WebSockets as ClientWebSockets
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.header
import io.ktor.client.request.url
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.request.path
import io.ktor.server.request.queryString
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets as ServerWebSockets
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.Frame
import io.ktor.websocket.CloseReason
import io.ktor.websocket.readBytes
import io.ktor.websocket.readText
import io.ktor.websocket.send
import java.util.concurrent.atomic.AtomicInteger
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

class WebSocketProxyTest {
    @Test
    fun `websocket admission rejects origin and auth failures before upgrade`() = runBlocking {
        val runtime = GatewayRuntime.create(webSocketConfig(upstreamPort = 1), secretResolver())
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            installGateway(runtime)
        }.start(wait = false)
        val port = server.engine.resolvedConnectors().single().port

        try {
            val missingOrigin = rawRequest(port, "/ws", upgrade = true)
            val unlistedOrigin = rawRequest(
                port,
                "/ws",
                upgrade = true,
                origins = listOf("https://attacker.example"),
                apiKey = API_KEY,
            )
            val duplicateOrigin = rawRequest(
                port,
                "/ws",
                upgrade = true,
                origins = listOf(ALLOWED_ORIGIN, ALLOWED_ORIGIN),
                apiKey = API_KEY,
            )
            val missingAuth = rawRequest(port, "/ws", upgrade = true, origins = listOf(ALLOWED_ORIGIN))
            val plainHttp = rawRequest(port, "/ws", origins = listOf(ALLOWED_ORIGIN), apiKey = API_KEY)
            val plainHttpRoute = rawRequest(port, "/api", apiKey = API_KEY)
            val upgradeOnHttpRoute = rawRequest(
                port,
                "/api",
                upgrade = true,
                origins = listOf(ALLOWED_ORIGIN),
                apiKey = API_KEY,
            )

            assertTrue(missingOrigin.startsWith("HTTP/1.1 403"), missingOrigin)
            assertTrue(missingOrigin.contains("{\"error\":\"websocket_origin_forbidden\"}"), missingOrigin)
            assertTrue(unlistedOrigin.startsWith("HTTP/1.1 403"), unlistedOrigin)
            assertTrue(duplicateOrigin.startsWith("HTTP/1.1 403"), duplicateOrigin)
            assertTrue(missingAuth.startsWith("HTTP/1.1 401"), missingAuth)
            assertTrue(missingAuth.contains("WWW-Authenticate: ApiKey", ignoreCase = true), missingAuth)
            assertTrue(missingAuth.contains("{\"error\":\"authentication_required\"}"), missingAuth)
            assertTrue(plainHttp.startsWith("HTTP/1.1 426"), plainHttp)
            assertTrue(plainHttp.contains("{\"error\":\"websocket_upgrade_required\"}"), plainHttp)
            assertTrue(plainHttpRoute.startsWith("HTTP/1.1 502"), plainHttpRoute)
            assertTrue(!plainHttpRoute.contains("websocket_route_not_found"), plainHttpRoute)
            assertTrue(upgradeOnHttpRoute.startsWith("HTTP/1.1 404"), upgradeOnHttpRoute)
            assertTrue(upgradeOnHttpRoute.contains("{\"error\":\"websocket_route_not_found\"}"), upgradeOnHttpRoute)
        } finally {
            server.stop(0, 1_000)
            runtime.close()
        }
    }

    @Test
    fun `authenticated websocket proxies frames and sanitized handshake metadata in both directions`() = runBlocking {
        val capture = CompletableDeferred<HandshakeCapture>()
        val upstreamConnections = AtomicInteger()
        val upstreamFrames = AtomicInteger()
        val upstream = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            install(ServerWebSockets) {
                maxFrameSize = 2_097_152
            }
            routing {
                webSocket("/{path...}") {
                    upstreamConnections.incrementAndGet()
                    capture.complete(
                        HandshakeCapture(
                            path = call.request.path(),
                            query = call.request.queryString(),
                            origin = call.request.headers[HttpHeaders.Origin],
                            cookie = call.request.headers[HttpHeaders.Cookie],
                            apiKey = call.request.headers[API_KEY_HEADER],
                            forwardedHost = call.request.headers["X-Forwarded-Host"],
                            forwardedProto = call.request.headers["X-Forwarded-Proto"],
                            forwardedFor = call.request.headers["X-Forwarded-For"],
                            injectedProof = call.request.headers["X-Edge-Proof"],
                            forwarded = call.request.headers[HttpHeaders.Forwarded],
                            subprotocol = call.request.headers["Sec-WebSocket-Protocol"],
                        ),
                    )
                    send(Frame.Text("upstream-ready"))
                    for (frame in incoming) {
                        when (frame) {
                            is Frame.Text -> {
                                upstreamFrames.incrementAndGet()
                                send(Frame.Text("echo:${frame.readText()}"))
                            }
                            is Frame.Binary -> {
                                upstreamFrames.incrementAndGet()
                                send(Frame.Binary(true, frame.readBytes().reversedArray()))
                            }
                            else -> Unit
                        }
                    }
                }
            }
        }.start(wait = false)
        val upstreamPort = upstream.engine.resolvedConnectors().single().port
        val runtime = GatewayRuntime.create(
            webSocketConfig(upstreamPort, routeHost = "127.0.0.1"),
            secretResolver(),
        )
        val gateway = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            installGateway(runtime)
        }.start(wait = false)
        val gatewayPort = gateway.engine.resolvedConnectors().single().port
        val socketClient = HttpClient(CIO) {
            install(ClientWebSockets)
        }

        try {
            val session = withTimeout(5_000) {
                socketClient.webSocketSession {
                    url("ws://127.0.0.1:$gatewayPort/ws/maps?room=alpha%20beta&view=live")
                    header(HttpHeaders.Origin, ALLOWED_ORIGIN)
                    header(HttpHeaders.Cookie, "auth_session_cookie=session-value; theme=dark")
                    header(API_KEY_HEADER, API_KEY)
                    header("X-Forwarded-For", "203.0.113.10")
                    header(HttpHeaders.Forwarded, "for=203.0.113.10;proto=http")
                    header("X-Edge-Proof", "attacker-value")
                    header("Sec-WebSocket-Protocol", "attacker-protocol")
                }
            }
            try {
                withTimeout(5_000) { capture.await() }
                val first = withTimeout(5_000) { session.incoming.receiveCatching() }
                assertTrue(first.isSuccess, "downstream closed before first frame")
                assertEquals("upstream-ready", (first.getOrThrow() as Frame.Text).readText())
                withTimeout(5_000) { session.send(Frame.Text("hello")) }
                assertEquals(
                    "echo:hello",
                    (withTimeout(5_000) { session.incoming.receive() } as Frame.Text).readText(),
                )
                withTimeout(5_000) { session.send(Frame.Binary(true, byteArrayOf(1, 2, 3, 4))) }
                assertContentEquals(
                    byteArrayOf(4, 3, 2, 1),
                    (withTimeout(5_000) { session.incoming.receive() } as Frame.Binary).readBytes(),
                )
                withTimeout(5_000) { session.send(Frame.Binary(true, ByteArray(1_048_577))) }
                val close = withTimeout(5_000) { session.closeReason.await() }
                assertEquals(CloseReason.Codes.TOO_BIG.code, close?.code)
            } finally {
                session.cancel()
            }

            val observed = capture.await()
            assertEquals("/ws/maps", observed.path)
            assertEquals("room=alpha%20beta&view=live", observed.query)
            assertEquals(ALLOWED_ORIGIN, observed.origin)
            assertEquals("auth_session_cookie=session-value; theme=dark", observed.cookie)
            assertEquals(API_KEY, observed.apiKey)
            assertEquals("127.0.0.1:$gatewayPort", observed.forwardedHost)
            assertEquals("https", observed.forwardedProto)
            assertNotEquals("203.0.113.10", observed.forwardedFor)
            assertTrue(observed.forwardedFor.orEmpty().isNotBlank())
            assertEquals(EDGE_PROOF, observed.injectedProof)
            assertNull(observed.forwarded)
            assertNull(observed.subprotocol)
            assertEquals(1, upstreamConnections.get())
            assertEquals(2, upstreamFrames.get())
        } finally {
            socketClient.close()
            gateway.stop(0, 1_000)
            runtime.close()
            upstream.stop(0, 1_000)
        }
    }

    @Test
    fun `authenticated websocket closes when its bounded connection lease expires`() = runBlocking {
        val upstreamConnected = CompletableDeferred<Unit>()
        val upstreamClosed = CompletableDeferred<CloseReason?>()
        val upstream = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            install(ServerWebSockets)
            routing {
                webSocket("/{path...}") {
                    upstreamConnected.complete(Unit)
                    send(Frame.Text("lease-ready"))
                    for (frame in incoming) {
                        if (frame is Frame.Text) send(Frame.Text(frame.readText()))
                    }
                    upstreamClosed.complete(closeReason.await())
                }
            }
        }.start(wait = false)
        val upstreamPort = upstream.engine.resolvedConnectors().single().port
        val runtime = GatewayRuntime.create(
            webSocketConfig(
                upstreamPort = upstreamPort,
                routeHost = "127.0.0.1",
                maxWebSocketConnectionMillis = 1_000,
            ),
            secretResolver(),
        )
        val gateway = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            installGateway(runtime)
        }.start(wait = false)
        val gatewayPort = gateway.engine.resolvedConnectors().single().port
        val socketClient = HttpClient(CIO) {
            install(ClientWebSockets)
        }

        try {
            val session = withTimeout(5_000) {
                socketClient.webSocketSession {
                    url("ws://127.0.0.1:$gatewayPort/ws")
                    header(HttpHeaders.Origin, ALLOWED_ORIGIN)
                    header(API_KEY_HEADER, API_KEY)
                }
            }
            try {
                withTimeout(5_000) { upstreamConnected.await() }
                assertEquals(
                    "lease-ready",
                    (withTimeout(5_000) { session.incoming.receive() } as Frame.Text).readText(),
                )
                val close = withTimeout(5_000) { session.closeReason.await() }
                assertEquals(CloseReason.Codes.VIOLATED_POLICY.code, close?.code)
                val upstreamClose = withTimeout(5_000) { upstreamClosed.await() }
                assertEquals(CloseReason.Codes.GOING_AWAY.code, upstreamClose?.code)
            } finally {
                session.cancel()
            }
        } finally {
            socketClient.close()
            gateway.stop(0, 1_000)
            runtime.close()
            upstream.stop(0, 1_000)
        }
    }

    private fun webSocketConfig(
        upstreamPort: Int,
        routeHost: String = HOST,
        maxWebSocketConnectionMillis: Long = 300_000,
    ): GatewayConfig = GatewayConfig(
        version = 1,
        service = ServiceConfig("websocket-runtime-test"),
        server = ServerConfig(externalScheme = "https"),
        security = SecurityConfig(
            maxWebSocketFrameBytes = 1_048_576,
            webSocketFrameQueueCapacity = 2,
            maxWebSocketConnectionMillis = maxWebSocketConnectionMillis,
        ),
        auth = AuthConfig(
            providers = mapOf(
                AUTH_PROVIDER to ProviderConfig(
                    type = "api-key",
                    options = mapOf(
                        "header" to API_KEY_HEADER,
                        "secretRef" to "env://TEST_API_KEY",
                    ),
                ),
            ),
        ),
        routes = listOf(
            RouteConfig(
                id = "websocket-route",
                match = RouteMatchConfig(setOf(routeHost), "/ws", setOf("GET")),
                upstream = UpstreamConfig(
                    url = "http://127.0.0.1:$upstreamPort",
                    connectTimeoutMillis = 1_000,
                    requestTimeoutMillis = 3_000,
                    requestHeaders = mapOf("X-Edge-Proof" to "env://EDGE_PROOF"),
                    websocket = true,
                    websocketOrigins = setOf(ALLOWED_ORIGIN),
                ),
                policies = RoutePoliciesConfig(auth = AUTH_PROVIDER, forwardCredential = true),
            ),
            RouteConfig(
                id = "http-route",
                match = RouteMatchConfig(setOf(routeHost), "/api", setOf("GET")),
                upstream = UpstreamConfig("http://127.0.0.1:$upstreamPort"),
                policies = RoutePoliciesConfig(auth = AUTH_PROVIDER),
            ),
        ),
    )

    private fun secretResolver(): SecretResolver = SecretResolver { reference ->
        when (reference.value) {
            "env://TEST_API_KEY" -> API_KEY.toCharArray()
            "env://EDGE_PROOF" -> EDGE_PROOF.toCharArray()
            else -> null
        }
    }

    private fun rawRequest(
        port: Int,
        path: String,
        upgrade: Boolean = false,
        origins: List<String> = emptyList(),
        apiKey: String? = null,
    ): String = Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 3_000
        val request = buildString {
            append("GET $path HTTP/1.1\r\n")
            append("Host: $HOST\r\n")
            if (upgrade) {
                append("Connection: Upgrade\r\n")
                append("Upgrade: websocket\r\n")
                append("Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n")
                append("Sec-WebSocket-Version: 13\r\n")
            } else {
                append("Connection: close\r\n")
            }
            origins.forEach { append("Origin: $it\r\n") }
            apiKey?.let { append("$API_KEY_HEADER: $it\r\n") }
            append("\r\n")
        }
        socket.getOutputStream().write(request.toByteArray(StandardCharsets.US_ASCII))
        socket.getOutputStream().flush()
        val reader = socket.getInputStream().bufferedReader(StandardCharsets.UTF_8)
        val status = reader.readLine().orEmpty()
        val headers = mutableListOf<String>()
        var contentLength = 0
        while (true) {
            val line = reader.readLine() ?: break
            if (line.isEmpty()) break
            headers += line
            if (line.startsWith("Content-Length:", ignoreCase = true)) {
                contentLength = line.substringAfter(':').trim().toInt()
            }
        }
        val body = CharArray(contentLength)
        var offset = 0
        while (offset < contentLength) {
            val read = reader.read(body, offset, contentLength - offset)
            if (read < 0) break
            offset += read
        }
        buildString {
            appendLine(status)
            headers.forEach(::appendLine)
            append(body, 0, offset)
        }
    }

    private data class HandshakeCapture(
        val path: String,
        val query: String,
        val origin: String?,
        val cookie: String?,
        val apiKey: String?,
        val forwardedHost: String?,
        val forwardedProto: String?,
        val forwardedFor: String?,
        val injectedProof: String?,
        val forwarded: String?,
        val subprotocol: String?,
    )

    private companion object {
        const val HOST = "ws.example.test"
        const val ALLOWED_ORIGIN = "https://app.example.test"
        const val AUTH_PROVIDER = "websocket-key"
        const val API_KEY_HEADER = "X-API-Key"
        const val API_KEY = "websocket-secret"
        const val EDGE_PROOF = "trusted-edge-proof"
    }
}
