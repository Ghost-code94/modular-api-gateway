package io.github.ghostcode94.gateway.app

import io.github.ghostcode94.gateway.config.GatewayConfig
import io.github.ghostcode94.gateway.config.NormalizedAuthority
import io.github.ghostcode94.gateway.config.ServiceConfig
import io.github.ghostcode94.gateway.runtime.ktor.GatewayRuntime
import io.github.ghostcode94.gateway.runtime.ktor.TrustedRequestOrigin
import io.github.ghostcode94.gateway.runtime.ktor.installGateway
import io.ktor.server.engine.EngineConnectorBuilder
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.coroutines.runBlocking

class NettyRequestOriginExtractorTest {
    @Test
    fun `requires a raw HTTP 2 authority and supported scheme`() {
        assertEquals(
            TrustedRequestOrigin(NormalizedAuthority("api.example", 8443), "https"),
            resolveHttp2(listOf("API.EXAMPLE:8443"), schemes = listOf("https"), transportScheme = "https"),
        )
        assertNull(resolveHttp2(emptyList(), schemes = listOf("https"), transportScheme = "https"))
        assertNull(resolveHttp2(listOf("api.example"), schemes = listOf("gopher"), transportScheme = "https"))
        assertNull(resolveHttp2(listOf("api.example"), schemes = listOf("https"), transportScheme = "http"))
        assertNull(
            resolveHttp2(
                listOf("api.example:not-a-port"),
                schemes = listOf("https"),
                transportScheme = "https",
            ),
        )
        assertNull(
            resolveHttp2(
                listOf("api.example", "attacker.example"),
                schemes = listOf("https"),
                transportScheme = "https",
            ),
        )
        assertNull(
            resolveHttp2(
                listOf("api.example"),
                schemes = listOf("https", "http"),
                transportScheme = "https",
            ),
        )
        assertNull(resolveHttp2(listOf("api.example"), methods = emptyList()))
        assertNull(resolveHttp2(listOf("api.example"), paths = emptyList()))
        assertNull(resolveHttp2(listOf("api.example"), methods = listOf("CONNECT")))
    }

    @Test
    fun `rejects an HTTP 2 Host field that conflicts with authority`() {
        assertEquals(
            TrustedRequestOrigin(NormalizedAuthority("api.example", 443), "https"),
            resolveHttp2(listOf("api.example:443"), listOf("API.EXAMPLE")),
        )
        assertNull(
            resolveHttp2(
                listOf("api.example"),
                listOf("attacker.example"),
            ),
        )
        assertNull(
            resolveHttp2(
                listOf("api.example"),
                listOf("api.example", "api.example"),
            ),
        )
    }

    @Test
    fun `reads a real h2c authority from Netty pseudoheaders`() = runBlocking {
        val runtime = GatewayRuntime.create(
            GatewayConfig(version = 1, service = ServiceConfig("h2c-test")),
        )
        val server = embeddedServer(
            factory = Netty,
            configure = {
                enableH2c = true
                connectors.add(
                    EngineConnectorBuilder().apply {
                        host = "127.0.0.1"
                        port = 0
                    },
                )
            },
            module = { installGateway(runtime, NettyRequestOriginExtractor.INSTANCE) },
        ).start(wait = false)
        val port = server.engine.resolvedConnectors().single().port

        try {
            val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_2).build()
            val request = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/live")).GET().build()
            val response = client.send(
                request,
                HttpResponse.BodyHandlers.ofString(),
            )

            assertEquals(HttpClient.Version.HTTP_2, response.version())
            assertEquals(200, response.statusCode(), response.body())
            assertEquals("{\"status\":\"UP\"}", response.body())
        } finally {
            server.stop(0, 1_000)
            runtime.close()
        }
    }

    private fun resolveHttp2(
        authorities: List<String>,
        hosts: List<String> = emptyList(),
        schemes: List<String> = listOf("https"),
        methods: List<String> = listOf("GET"),
        paths: List<String> = listOf("/"),
        transportScheme: String = "https",
    ): TrustedRequestOrigin? = NettyHttp2AuthorityResolver.resolve(
        authorities,
        hosts,
        schemes,
        methods,
        paths,
        transportScheme,
    )
}
