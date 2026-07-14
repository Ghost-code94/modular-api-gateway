package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.GatewayConfig
import io.github.ghostcode94.gateway.config.RouteConfig
import io.github.ghostcode94.gateway.config.RouteMatchConfig
import io.github.ghostcode94.gateway.config.RoutePoliciesConfig
import io.github.ghostcode94.gateway.config.ServiceConfig
import io.github.ghostcode94.gateway.config.UpstreamConfig
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RouteTableTest {
    private val table = RouteTable(
        GatewayConfig(
            version = 1,
            service = ServiceConfig("test"),
            routes = listOf(
                route("api", "/api", "http://general.local/base"),
                route("admin", "/api/admin", "https://admin.local", stripPrefix = true),
            ),
        ),
    )

    @Test
    fun `uses exact host method and longest segment prefix`() {
        val match = table.resolve(IncomingRouteRequest("GET", "API.LOCAL:8443", "/api/admin/users"))

        assertEquals("admin", match?.route?.id)
        assertEquals("/users", match?.upstreamPath)
        assertEquals("https://admin.local/users?q=one", match?.targetUrl("q=one"))
    }

    @Test
    fun `does not match partial path segments or wrong methods`() {
        assertNull(table.resolve(IncomingRouteRequest("GET", "api.local", "/apiary")))
        assertNull(table.resolve(IncomingRouteRequest("POST", "api.local", "/api")))
    }

    @Test
    fun `preserves encoded path and query octets when building the upstream URL`() {
        val match = table.resolve(IncomingRouteRequest("GET", "api.local", "/api/files/a%20b"))

        assertEquals(
            "http://general.local/base/api/files/a%20b?redirect=a%2Fb",
            match?.targetUrl("redirect=a%2Fb"),
        )

        val unicode = table.resolve(IncomingRouteRequest("GET", "api.local", "/api/caf%C3%A9"))
        assertEquals("http://general.local/base/api/caf%C3%A9", unicode?.targetUrl(null))
    }

    @Test
    fun `canonicalizes an encoded route name before selecting policy`() {
        val match = table.resolve(IncomingRouteRequest("GET", "api.local", "/%61pi/%61dmin/users"))

        assertEquals("admin", match?.route?.id)
        assertEquals("/users", match?.upstreamPath)
    }

    @Test
    fun `rejects ambiguous request paths before route selection`() {
        listOf("/%2fapi", "/%2e/api", "/api//admin", "/api\\admin").forEach { path ->
            assertNull(table.resolve(IncomingRouteRequest("GET", "api.local", path)), path)
        }
    }

    @Test
    fun `distinguishes accepted hosts from configured routes`() {
        assertTrue(table.acceptsHost("localhost:8080"))
        assertTrue(table.acceptsHost("api.local"))
        assertFalse(table.acceptsHost("unknown.local"))
        assertTrue(table.acceptsManagementHost("localhost:8080"))
        assertFalse(table.acceptsManagementHost("api.local"))
    }

    @Test
    fun `matches unicode and punycode forms as the same hostname`() {
        assertEquals("api", table.resolve(IncomingRouteRequest("GET", "API.LOCAL", "/api"))?.route?.id)

        val unicodeTable = RouteTable(
            GatewayConfig(
                version = 1,
                service = ServiceConfig("test"),
                routes = listOf(route("unicode", "/api", "http://general.local").copy(
                    match = RouteMatchConfig(setOf("tést.example"), "/api", setOf("GET")),
                )),
            ),
        )
        assertEquals(
            "unicode",
            unicodeTable.resolve(IncomingRouteRequest("GET", "xn--tst-bma.example", "/api"))?.route?.id,
        )
    }

    private fun route(id: String, path: String, upstream: String, stripPrefix: Boolean = false) = RouteConfig(
        id = id,
        match = RouteMatchConfig(setOf("api.local"), path, setOf("GET")),
        upstream = UpstreamConfig(upstream, stripPrefix),
        policies = RoutePoliciesConfig("anonymous"),
    )
}
