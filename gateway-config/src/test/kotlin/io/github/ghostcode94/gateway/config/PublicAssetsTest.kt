package io.github.ghostcode94.gateway.config

import com.fasterxml.jackson.databind.json.JsonMapper
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.inputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import com.fasterxml.jackson.databind.JsonNode

class PublicAssetsTest {
    private val repositoryRoot: Path = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
        .first { Files.isDirectory(it.resolve("gateway-config")) && Files.isRegularFile(it.resolve("pom.xml")) }

    @Test
    fun `checked in schema is valid json`() {
        val schema = repositoryRoot.resolve("config/schema/gateway.schema.json")

        val tree = schema.inputStream().use { JsonMapper.builder().build().readTree(it) }

        assertEquals("https://json-schema.org/draft/2020-12/schema", tree["${'$'}schema"].textValue())
        assertTrue(tree["${'$'}defs"].has("route"))
        assertTrue(tree["properties"].has("dataManagement"))
        assertTrue(tree["${'$'}defs"]["pluginArtifact"]["properties"].has("allowedRedirectHosts"))
    }

    @Test
    fun `basic example loads through the strict production loader`() {
        val example = repositoryRoot.resolve("examples/basic/gateway.yaml")

        val config = GatewayConfigLoader(emptyMap()).load(example)

        assertEquals("example-gateway", config.service.name)
        assertEquals("echo-route", config.routes.single().id)
        assertEquals("demo-key", config.routes.single().policies.auth)
    }

    @Test
    fun `session backed integration template passes strict base validation`() {
        val example = repositoryRoot.resolve("examples/session-backed/gateway.yaml")

        val config = GatewayConfigLoader(emptyMap()).load(example)

        val sessionProvider = config.auth.providers.getValue("browser-session")
        assertEquals("dual-session", sessionProvider.type)
        assertEquals("default", sessionProvider.options["tenantId"])
        assertEquals("session-manager.flycast", sessionProvider.options["host"])
        assertEquals("80", sessionProvider.options["port"])
        assertEquals("false", sessionProvider.options["tls"])
        assertEquals(300_000, config.security.maxWebSocketConnectionMillis)
        assertTrue(config.routes.any { it.id == "protected-api" && it.policies.forwardCredential })
        assertTrue(config.routes.single { it.id == "api-preflight" }.let {
            it.policies.auth == "anonymous" && it.match.methods == setOf("OPTIONS")
        })
        assertTrue("OPTIONS" !in config.routes.single { it.id == "protected-api" }.match.methods)
        assertTrue(config.routes.none { it.match.pathPrefix == "/api/public-config" })
        assertTrue(config.routes.all { it.match.hosts == setOf("api.example.com") })
        val websocketRoutes = config.routes.filter { it.upstream.websocket }
        assertEquals(setOf("/ws", "/ws/maps"), websocketRoutes.map { it.match.pathPrefix }.toSet())
        assertTrue(websocketRoutes.all {
            it.match.methods == setOf("GET") &&
                it.upstream.websocketOrigins == setOf("https://app.example.com") &&
                it.policies.auth == "browser-session" &&
                it.policies.forwardCredential
        })
        assertEquals(
            setOf("/api/logout", "/logout"),
            config.routes
                .filter { it.id.endsWith("cookie-cleanup") }
                .onEach {
                    assertEquals(setOf("POST"), it.match.methods)
                    assertEquals("anonymous", it.policies.auth)
                    assertTrue("X-Example-Edge-Auth" in it.upstream.requestHeaders)
                }
                .map { it.match.pathPrefix }
                .toSet(),
        )
    }

    @Test
    fun `redis data plugin development example passes strict base validation`() {
        val example = repositoryRoot.resolve("examples/redis-data/gateway.yaml")

        val config = GatewayConfigLoader(emptyMap()).load(example)

        val artifact = config.plugins.artifacts.single()
        assertEquals("modular-api-redis-plugin", artifact.id)
        assertEquals(
            "52c5a3dd79b52eff90ab5ca27f5be7650f21f388349bcd3e7b0193295a4d2c6e",
            artifact.sha256,
        )
        val provider = config.dataManagement.providers.getValue("application-cache")
        assertEquals("modular-api-redis-data", provider.type)
        assertEquals("env://REDIS_URL", provider.options["redisUrlRef"])
        assertEquals("application", provider.options["namespace"])
        assertTrue(config.routes.isEmpty())
    }

    @Test
    fun `schema path and method patterns track runtime validation corpus`() {
        val tree = schemaTree()
        val pathSchema = tree["${'$'}defs"]["absolutePath"]
        val pathPattern = Regex(pathSchema["pattern"].textValue())
        val excludedPathPatterns = pathSchema["allOf"].map { Regex(it["not"]["pattern"].textValue()) }
        val methodPattern = Regex(
            tree["${'$'}defs"]["match"]["properties"]["methods"]["items"]["pattern"].textValue(),
        )

        mapOf(
            "/" to true,
            "/api" to true,
            "/v1..2" to true,
            "/api/" to false,
            "/api//items" to false,
            "/api/../items" to false,
            "/%61pi" to false,
            "/api\\items" to false,
            "/api;items" to false,
            "/health/{id}" to false,
            "api" to false,
        ).forEach { (path, expected) ->
            val schemaAllows = pathPattern.containsMatchIn(path) &&
                excludedPathPatterns.none { it.containsMatchIn(path) }
            assertEquals(expected, schemaAllows, "schema path decision for $path")
            assertEquals(expected, runtimeAllows(path, "GET"), "runtime path decision for $path")
        }

        mapOf("GET" to true, "get" to true, "gEt" to true, "TRACE" to false).forEach { (method, expected) ->
            assertEquals(expected, methodPattern.matches(method), "schema method decision for $method")
            assertEquals(expected, runtimeAllows("/api", method), "runtime method decision for $method")
        }
    }

    private fun runtimeAllows(path: String, method: String): Boolean = runCatching {
        GatewayConfigValidator().validate(
            GatewayConfig(
                version = 1,
                service = ServiceConfig("schema-test"),
                routes = listOf(
                    RouteConfig(
                        id = "schema-route",
                        match = RouteMatchConfig(setOf("api.local"), path, setOf(method)),
                        upstream = UpstreamConfig("http://upstream.local"),
                        policies = RoutePoliciesConfig("anonymous"),
                    ),
                ),
            ),
        )
    }.isSuccess

    private fun schemaTree(): JsonNode = repositoryRoot.resolve("config/schema/gateway.schema.json")
        .inputStream()
        .use { JsonMapper.builder().build().readTree(it) }
}
