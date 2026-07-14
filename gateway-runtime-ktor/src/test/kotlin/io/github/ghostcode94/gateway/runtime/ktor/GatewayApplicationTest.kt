package io.github.ghostcode94.gateway.runtime.ktor

import io.github.ghostcode94.gateway.config.AuthConfig
import io.github.ghostcode94.gateway.config.ConfigurationException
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
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.engine.cio.FailToConnectException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.headers
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.http.headersOf
import io.ktor.server.testing.testApplication
import io.ktor.utils.io.ByteReadChannel
import java.net.ConnectException
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty

class GatewayApplicationTest {
    @Test
    fun `liveness and readiness are available on an accepted management host`() = testApplication {
        val runtime = runtimeWith { respond("unused") }
        application { installGateway(runtime) }

        val live = client.get("/live") { header(HttpHeaders.Host, "localhost") }
        val ready = client.get("/ready") { header(HttpHeaders.Host, "localhost") }

        assertEquals(HttpStatusCode.OK, live.status)
        assertEquals("{\"status\":\"UP\"}", live.bodyAsText())
        assertEquals(HttpStatusCode.OK, ready.status)
        assertEquals("{\"status\":\"UP\",\"checks\":0}", ready.bodyAsText())
        assertEquals("nosniff", live.headers["X-Content-Type-Options"])
        assertNotNull(live.headers["X-Request-ID"])

        runtime.httpClient.close()
    }

    @Test
    fun `requests for an unknown host are rejected before route resolution`() = testApplication {
        val runtime = runtimeWith { respond("unused") }
        application { installGateway(runtime) }

        val response = client.get("/api/items") {
            header(HttpHeaders.Host, "attacker.example")
        }

        assertEquals(421, response.status.value)
        assertEquals("{\"error\":\"unrecognized_host\"}", response.bodyAsText())

        runtime.httpClient.close()
    }

    @Test
    fun `route host cannot access liveness unless it is also a management host`() = testApplication {
        val runtime = runtimeWith { respond("unused") }
        application { installGateway(runtime) }

        val response = client.get("/live") {
            header(HttpHeaders.Host, API_HOST)
        }

        assertEquals(421, response.status.value)
        assertEquals("{\"error\":\"unrecognized_host\"}", response.bodyAsText())

        runtime.httpClient.close()
    }

    @Test
    fun `an accepted host with no matching route returns not found`() = testApplication {
        val runtime = runtimeWith { respond("unused") }
        application { installGateway(runtime) }

        val response = client.get("/outside") {
            header(HttpHeaders.Host, API_HOST)
        }

        assertEquals(HttpStatusCode.NotFound, response.status)
        assertEquals("{\"error\":\"route_not_found\"}", response.bodyAsText())

        runtime.httpClient.close()
    }

    @Test
    fun `api key route rejects missing and wrong credentials`() = testApplication {
        val runtime = runtimeWith { respond("must not reach upstream") }
        application { installGateway(runtime) }

        val missing = client.get("/api/items") {
            header(HttpHeaders.Host, API_HOST)
        }
        val wrong = client.get("/api/items") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, "wrong-secret")
        }

        listOf(missing, wrong).forEach { response ->
            assertEquals(HttpStatusCode.Unauthorized, response.status)
            assertEquals("ApiKey", response.headers[HttpHeaders.WWWAuthenticate])
            assertEquals("{\"error\":\"authentication_required\"}", response.bodyAsText())
        }

        runtime.httpClient.close()
    }

    @Test
    fun `valid credential proxies rewritten path query and sanitized headers`() = testApplication {
        var upstreamRequest: HttpRequestData? = null
        val runtime = runtimeWith { request ->
            upstreamRequest = request
            respond(
                content = "proxied",
                status = HttpStatusCode.Created,
                headers = headersOf(
                    HttpHeaders.ContentType to listOf("text/plain; charset=UTF-8"),
                    "X-Upstream-Response" to listOf("visible"),
                    "X-Frame-Options" to listOf("ALLOWALL"),
                    "X-Request-ID" to listOf("upstream-controlled-id"),
                    HttpHeaders.Connection to listOf("X-Upstream-Internal"),
                    "Proxy-Connection" to listOf("keep-alive"),
                    "X-Upstream-Internal" to listOf("hidden"),
                ),
            )
        }
        application { installGateway(runtime) }

        val response = client.get("/api/items?tag=a%20b&limit=2") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, API_KEY)
            header("X-Custom-Request", "visible")
            header(HttpHeaders.Connection, "X-Remove-Me")
            header("Proxy-Connection", "keep-alive")
            header("X-Remove-Me", "hidden")
            header("Forwarded", "for=spoofed")
            header("Proxy", "http://attacker.invalid:8080")
            header("X-Forwarded-For", "spoofed")
            header("X-Forwarded-Prefix", "/spoofed")
            header("X-Real-IP", "198.51.100.10")
            header("True-Client-IP", "198.51.100.11")
            header("CF-Connecting-IP", "198.51.100.12")
            header("Fly-Client-IP", "198.51.100.13")
            header("X-HTTP-Method-Override", "DELETE")
            header("X-Original-URL", "/admin")
            header("X-Request-ID", REQUEST_ID)
        }

        assertEquals(HttpStatusCode.Created, response.status)
        assertEquals("proxied", response.bodyAsText())
        assertEquals("visible", response.headers["X-Upstream-Response"])
        assertEquals(listOf("DENY"), response.headers.getAll("X-Frame-Options"))
        assertEquals(listOf(REQUEST_ID), response.headers.getAll("X-Request-ID"))
        assertNull(response.headers["X-Upstream-Internal"])
        assertNull(response.headers["Proxy-Connection"])
        assertEquals(REQUEST_ID, response.headers["X-Request-ID"])

        val request = assertNotNull(upstreamRequest)
        assertEquals("https", request.url.protocol.name)
        assertEquals("upstream.example", request.url.host)
        assertEquals("/base/items", request.url.encodedPath)
        assertEquals("tag=a%20b&limit=2", request.url.encodedQuery)
        assertEquals("visible", request.headers["X-Custom-Request"])
        assertNull(request.headers[API_KEY_HEADER])
        assertNull(request.headers["X-Remove-Me"])
        assertNull(request.headers["Proxy-Connection"])
        assertNull(request.headers["Forwarded"])
        assertNull(request.headers["Proxy"])
        assertNull(request.headers[HttpHeaders.Host])
        assertNotEquals("spoofed", request.headers["X-Forwarded-For"])
        assertNull(request.headers["X-Forwarded-Prefix"])
        assertNull(request.headers["X-Real-IP"])
        assertNull(request.headers["True-Client-IP"])
        assertNull(request.headers["CF-Connecting-IP"])
        assertNull(request.headers["Fly-Client-IP"])
        assertNull(request.headers["X-HTTP-Method-Override"])
        assertNull(request.headers["X-Original-URL"])
        assertEquals(API_HOST, request.headers["X-Forwarded-Host"])
        assertEquals("http", request.headers["X-Forwarded-Proto"])
        assertEquals(REQUEST_ID, request.headers["X-Request-ID"])

        runtime.httpClient.close()
    }

    @Test
    fun `explicit trusted proxy settings forward public scheme and one canonical client address`() =
        testApplication {
            var upstreamRequest: HttpRequestData? = null
            val config = gatewayConfig(2_000, 1_048_576).copy(
                server = ServerConfig(
                    externalScheme = "https",
                    trustedProxyClientIpHeader = "X-Verified-Client-Address",
                ),
            )
            val runtime = runtimeWithConfig(config) { request ->
                upstreamRequest = request
                respond("ok")
            }
            application { installGateway(runtime) }

            val missing = client.get("/api/items") {
                header(HttpHeaders.Host, API_HOST)
                header(API_KEY_HEADER, API_KEY)
            }
            assertEquals(HttpStatusCode.BadRequest, missing.status)
            assertEquals("{\"error\":\"invalid_client_address\"}", missing.bodyAsText())

            listOf(
                "198.51.100.1, 10.0.0.1",
                "client.example",
                "198.51.100.1:443",
                "198.051.100.1",
                "999.1.1.1",
            ).forEach { invalidAddress ->
                val invalid = client.get("/api/items") {
                    header(HttpHeaders.Host, API_HOST)
                    header(API_KEY_HEADER, API_KEY)
                    header("X-Verified-Client-Address", invalidAddress)
                }
                assertEquals(HttpStatusCode.BadRequest, invalid.status, invalidAddress)
            }

            val duplicate = client.get("/api/items") {
                header(HttpHeaders.Host, API_HOST)
                header(API_KEY_HEADER, API_KEY)
                headers {
                    append("X-Verified-Client-Address", "198.51.100.1")
                    append("X-Verified-Client-Address", "198.51.100.2")
                }
            }
            assertEquals(HttpStatusCode.BadRequest, duplicate.status)

            val proxied = client.get("/api/items") {
                header(HttpHeaders.Host, API_HOST)
                header(API_KEY_HEADER, API_KEY)
                header("X-Verified-Client-Address", "2001:db8::1")
                header("X-Forwarded-For", "203.0.113.99")
                header("X-Forwarded-Proto", "http")
            }
            assertEquals(HttpStatusCode.OK, proxied.status)

            val request = assertNotNull(upstreamRequest)
            assertEquals("2001:db8:0:0:0:0:0:1", request.headers["X-Forwarded-For"])
            assertEquals("https", request.headers["X-Forwarded-Proto"])
            assertNull(request.headers["X-Verified-Client-Address"])
            runtime.httpClient.close()
        }

    @Test
    fun `invalid incoming request ID is replaced and valid request ID is propagated`() = testApplication {
        val seenRequestIds = mutableListOf<String?>()
        val runtime = runtimeWith { request ->
            seenRequestIds += request.headers["X-Request-ID"]
            respond("ok")
        }
        application { installGateway(runtime) }

        val invalid = client.get("/api/items") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, API_KEY)
            header("X-Request-ID", "bad")
        }
        val valid = client.get("/api/items") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, API_KEY)
            header("X-Request-ID", REQUEST_ID)
        }

        val replacement = assertNotNull(invalid.headers["X-Request-ID"])
        assertNotEquals("bad", replacement)
        assertTrue(replacement.length >= 8)
        assertEquals(REQUEST_ID, valid.headers["X-Request-ID"])
        assertEquals(replacement, seenRequestIds[0])
        assertEquals(REQUEST_ID, seenRequestIds[1])

        runtime.httpClient.close()
    }

    @Test
    fun `upstream request timeout returns gateway timeout without leaking details`() = testApplication {
        val runtime = runtimeWith(
            requestTimeoutMillis = 20,
            handler = {
                delay(250)
                respond("late")
            },
        )
        application { installGateway(runtime) }

        val response = client.get("/api/items") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, API_KEY)
        }

        assertEquals(HttpStatusCode.GatewayTimeout, response.status)
        assertEquals("{\"error\":\"upstream_timeout\"}", response.bodyAsText())
        assertFalse(response.bodyAsText().contains("upstream.example"))

        runtime.httpClient.close()
    }

    @Test
    fun `upstream connection failure returns bad gateway without leaking details`() = testApplication {
        val runtime = runtimeWith { throw ConnectException("upstream.example refused connection") }
        application { installGateway(runtime) }

        val response = client.get("/api/items") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, API_KEY)
        }

        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("{\"error\":\"upstream_unavailable\"}", response.bodyAsText())
        assertFalse(response.bodyAsText().contains("upstream.example"))

        runtime.httpClient.close()
    }

    @Test
    fun `CIO exhausted connection attempts return bad gateway`() = testApplication {
        val runtime = runtimeWith { throw FailToConnectException() }
        application { installGateway(runtime) }

        val response = client.get("/api/items") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, API_KEY)
        }

        assertEquals(HttpStatusCode.BadGateway, response.status)
        assertEquals("{\"error\":\"upstream_unavailable\"}", response.bodyAsText())
        runtime.httpClient.close()
    }

    @Test
    fun `upstream connection timeout returns gateway timeout`() = testApplication {
        val runtime = runtimeWith {
            throw ConnectTimeoutException("upstream.example timed out", ConnectException("timeout"))
        }
        application { installGateway(runtime) }

        val response = client.get("/api/items") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, API_KEY)
        }

        assertEquals(HttpStatusCode.GatewayTimeout, response.status)
        assertEquals("{\"error\":\"upstream_timeout\"}", response.bodyAsText())

        runtime.httpClient.close()
    }

    @Test
    fun `programmatic runtime creation validates configuration before allocating transport`() {
        val error = assertFailsWith<ConfigurationException> {
            GatewayRuntime.create(
                GatewayConfig(
                    version = 2,
                    service = ServiceConfig(name = "invalid-runtime"),
                ),
            )
        }

        assertTrue(error.errors.contains("version must be 1"))
    }

    @Test
    fun `oversized streaming body without content length returns payload too large`() = testApplication {
        var upstreamRequests = 0
        val runtime = runtimeWith(maxRequestBodyBytes = 8) {
            upstreamRequests++
            respond("must not reach upstream")
        }
        application { installGateway(runtime) }

        val response = client.post("/api/items") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, API_KEY)
            setBody(
                object : OutgoingContent.ReadChannelContent() {
                    override fun readFrom(): ByteReadChannel = ByteReadChannel("more-than-eight-bytes")
                },
            )
        }

        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        assertEquals("{\"error\":\"request_body_too_large\"}", response.bodyAsText())
        assertEquals(0, upstreamRequests)

        runtime.httpClient.close()
    }

    @Test
    fun `oversized declared body returns payload too large before proxying`() = testApplication {
        var upstreamRequests = 0
        val runtime = runtimeWith(maxRequestBodyBytes = 8) {
            upstreamRequests++
            respond("must not reach upstream")
        }
        application { installGateway(runtime) }

        val response = client.post("/api/items") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, API_KEY)
            setBody("ninebytes")
        }

        assertEquals(HttpStatusCode.PayloadTooLarge, response.status)
        assertEquals("{\"error\":\"request_body_too_large\"}", response.bodyAsText())
        assertEquals(0, upstreamRequests)

        runtime.httpClient.close()
    }

    @Test
    fun `ambiguous paths cannot fall through from protected routes to an anonymous root`() = testApplication {
        var upstreamRequests = 0
        val runtime = runtimeWithConfig(policyBoundaryConfig()) {
            upstreamRequests++
            respond("anonymous")
        }
        application { installGateway(runtime) }

        val protected = listOf("/admin", "/%61dmin", "/caf%C3%A9", "/users%3Aadmin")
        protected.forEach { path ->
            val response = client.get(path) { header(HttpHeaders.Host, API_HOST) }
            assertEquals(HttpStatusCode.Unauthorized, response.status, path)
        }

        listOf(
            "/%2fadmin" to "/%2fadmin",
            "/%2e/admin" to "/%2e/admin",
            "//admin" to "http://localhost//admin",
            "/%5Cadmin" to "/%5Cadmin",
        ).forEach { (label, url) ->
            val response = client.get(url) { header(HttpHeaders.Host, API_HOST) }
            assertEquals(HttpStatusCode.BadRequest, response.status, label)
            assertEquals("{\"error\":\"invalid_request_path\"}", response.bodyAsText(), label)
        }
        assertEquals(0, upstreamRequests)

        runtime.httpClient.close()
    }

    @Test
    fun `malformed request path and query escapes return stable bad requests`() = runBlocking {
        val runtime = runtimeWith { respond("must not reach upstream") }
        val server = embeddedServer(Netty, port = 0, host = "127.0.0.1") {
            installGateway(runtime)
        }.start(wait = false)
        val port = server.engine.resolvedConnectors().single().port

        try {
            mapOf(
                "/api/bad%xx" to "invalid_request_target",
                "/api/bad%2" to "invalid_request_target",
                "/api/%C0%AF" to "invalid_request_path",
                "/api/items?x=%zz" to "invalid_request_target",
                "/api/items?x=%2" to "invalid_request_target",
                "/api/items?x=%C0%AF" to "invalid_request_query",
            ).forEach { (target, code) ->
                val response = rawHttpGet(port, target)
                assertTrue(response.startsWith("HTTP/1.1 400"), "$target: $response")
                assertTrue(response.contains("{\"error\":\"$code\"}"), "$target: $response")
            }
            listOf(
                "Host: $API_HOST:80:evil",
                "Host: $API_HOST:0",
                "Host: $API_HOST:not-a-port",
                "Host: user@$API_HOST",
            ).forEach { hostHeaders ->
                val response = rawHttpGet(port, "/api/items", hostHeaders)
                assertTrue(response.startsWith("HTTP/1.1 400"), "$hostHeaders: $response")
                assertTrue(response.contains("{\"error\":\"invalid_request_authority\"}"), response)
            }
            val duplicateHost = rawHttpGet(
                port,
                "/api/items",
                "Host: $API_HOST\r\nHost: attacker.example",
            )
            assertTrue(duplicateHost.startsWith("HTTP/1.1 400"), duplicateHost)
        } finally {
            server.stop(0, 1_000)
            runtime.httpClient.close()
        }
    }

    @Test
    fun `runtime snapshots mutable policy configuration`() = testApplication {
        val responseHeaders = mutableMapOf("X-Snapshot" to "original")
        val config = gatewayConfig(2_000, 1_048_576).copy(
            security = SecurityConfig(responseHeaders = responseHeaders),
        )
        val runtime = runtimeWithConfig(config) { respond("ok") }
        responseHeaders["X-Injection"] = "mutated-after-validation"
        responseHeaders["X-Snapshot"] = "mutated"
        application { installGateway(runtime) }

        val response = client.get("/api/items") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, API_KEY)
        }

        assertEquals("original", response.headers["X-Snapshot"])
        assertNull(response.headers["X-Injection"])
        runtime.httpClient.close()
    }

    @Test
    fun `malformed upstream representation headers are omitted`() = testApplication {
        val runtime = runtimeWith {
            respond(
                content = "ok",
                headers = headersOf(
                    HttpHeaders.ContentType to listOf("not a content type"),
                    HttpHeaders.ContentLength to listOf("-1"),
                ),
            )
        }
        application { installGateway(runtime) }

        val response = client.get("/api/items") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, API_KEY)
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("ok", response.bodyAsText())
        assertNotEquals("not a content type", response.headers[HttpHeaders.ContentType])
        assertNotEquals("-1", response.headers[HttpHeaders.ContentLength])
        runtime.httpClient.close()
    }

    @Test
    fun `connection nominated upstream representation headers are omitted`() = testApplication {
        val runtime = runtimeWith {
            respond(
                content = "ok",
                headers = headersOf(
                    HttpHeaders.Connection to listOf("Content-Type"),
                    HttpHeaders.ContentType to listOf("application/x-untrusted"),
                ),
            )
        }
        application { installGateway(runtime) }

        val response = client.get("/api/items") {
            header(HttpHeaders.Host, API_HOST)
            header(API_KEY_HEADER, API_KEY)
        }

        assertEquals(HttpStatusCode.OK, response.status)
        assertEquals("ok", response.bodyAsText())
        assertNotEquals("application/x-untrusted", response.headers[HttpHeaders.ContentType])
        val nominatedHeaders = headersOf(
            HttpHeaders.Connection to listOf("Content-Type, Content-Length"),
            HttpHeaders.ContentType to listOf("application/x-untrusted"),
            HttpHeaders.ContentLength to listOf("42"),
        )
        assertNull(HeaderSanitizer.responseContentType(nominatedHeaders))
        assertNull(HeaderSanitizer.responseContentLength(nominatedHeaders))
        runtime.httpClient.close()
    }

    private fun runtimeWith(
        requestTimeoutMillis: Long = 2_000,
        maxRequestBodyBytes: Long = 1_048_576,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): GatewayRuntime {
        return runtimeWithConfig(gatewayConfig(requestTimeoutMillis, maxRequestBodyBytes), handler)
    }

    private fun runtimeWithConfig(
        config: GatewayConfig,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): GatewayRuntime {
        val httpClient = HttpClient(MockEngine(handler)) {
            expectSuccess = false
            followRedirects = false
            install(HttpTimeout)
        }
        return GatewayRuntime.create(
            config = config,
            secretResolver = SecretResolver { reference ->
                if (reference.value == "env://TEST_API_KEY") API_KEY.toCharArray() else null
            },
            httpClient = httpClient,
        )
    }

    private fun policyBoundaryConfig(): GatewayConfig = gatewayConfig(2_000, 1_048_576).copy(
        routes = listOf(
            RouteConfig(
                id = "protected-admin",
                match = RouteMatchConfig(setOf(API_HOST), "/admin", setOf("GET")),
                upstream = UpstreamConfig("https://upstream.example"),
                policies = RoutePoliciesConfig(AUTH_PROVIDER),
            ),
            RouteConfig(
                id = "protected-unicode",
                match = RouteMatchConfig(setOf(API_HOST), "/café", setOf("GET")),
                upstream = UpstreamConfig("https://upstream.example"),
                policies = RoutePoliciesConfig(AUTH_PROVIDER),
            ),
            RouteConfig(
                id = "protected-reserved",
                match = RouteMatchConfig(setOf(API_HOST), "/users:admin", setOf("GET")),
                upstream = UpstreamConfig("https://upstream.example"),
                policies = RoutePoliciesConfig(AUTH_PROVIDER),
            ),
            RouteConfig(
                id = "anonymous-root",
                match = RouteMatchConfig(setOf(API_HOST), "/", setOf("GET")),
                upstream = UpstreamConfig("https://upstream.example"),
                policies = RoutePoliciesConfig("anonymous"),
            ),
        ),
    )

    private fun rawHttpGet(
        port: Int,
        target: String,
        hostHeaders: String = "Host: $API_HOST",
    ): String = Socket("127.0.0.1", port).use { socket ->
        socket.soTimeout = 3_000
        socket.getOutputStream().write(
            "GET $target HTTP/1.1\r\n$hostHeaders\r\nConnection: close\r\n\r\n"
                .toByteArray(StandardCharsets.US_ASCII),
        )
        socket.getOutputStream().flush()
        socket.getInputStream().readBytes().toString(StandardCharsets.UTF_8)
    }

    private fun gatewayConfig(
        requestTimeoutMillis: Long,
        maxRequestBodyBytes: Long,
    ): GatewayConfig = GatewayConfig(
        version = 1,
        service = ServiceConfig(name = "runtime-test"),
        security = SecurityConfig(maxRequestBodyBytes = maxRequestBodyBytes),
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
                id = "api-route",
                match = RouteMatchConfig(
                    hosts = setOf(API_HOST),
                    pathPrefix = "/api",
                    methods = setOf("GET", "POST"),
                ),
                upstream = UpstreamConfig(
                    url = "https://upstream.example/base",
                    stripPrefix = true,
                    connectTimeoutMillis = 100,
                    requestTimeoutMillis = requestTimeoutMillis,
                ),
                policies = RoutePoliciesConfig(auth = AUTH_PROVIDER),
            ),
        ),
    )

    private companion object {
        const val API_HOST = "api.example.test"
        const val API_KEY_HEADER = "X-API-Key"
        const val API_KEY = "test-secret"
        const val AUTH_PROVIDER = "partner-key"
        const val REQUEST_ID = "request-id-12345"
    }
}
