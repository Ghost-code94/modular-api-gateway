package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.AuthConfig
import io.github.ghostcode94.gateway.config.ConfigurationException
import io.github.ghostcode94.gateway.config.GatewayConfig
import io.github.ghostcode94.gateway.config.ProviderConfig
import io.github.ghostcode94.gateway.config.RouteConfig
import io.github.ghostcode94.gateway.config.RouteMatchConfig
import io.github.ghostcode94.gateway.config.RoutePoliciesConfig
import io.github.ghostcode94.gateway.config.ServiceConfig
import io.github.ghostcode94.gateway.config.UpstreamConfig
import io.github.ghostcode94.gateway.spi.SecretResolver
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class GatewayComponentsTest {
    @Test
    fun `rejects and erases a blank secret returned by a custom resolver`() {
        val secret = charArrayOf(' ', '\t')
        val config = GatewayConfig(
            version = 1,
            service = ServiceConfig("test"),
            auth = AuthConfig(
                mapOf(
                    "test-key" to ProviderConfig(
                        type = "api-key",
                        options = mapOf("header" to "X-API-Key", "secretRef" to "custom://key"),
                    ),
                ),
            ),
            routes = listOf(
                RouteConfig(
                    id = "test-route",
                    match = RouteMatchConfig(setOf("api.example.test"), "/api"),
                    upstream = UpstreamConfig("https://upstream.example.test"),
                    policies = RoutePoliciesConfig(auth = "test-key"),
                ),
            ),
        )

        val error = assertFailsWith<ConfigurationException> {
            GatewayComponents.fromConfig(
                config,
                SecretResolver { secret },
                listOf(ApiKeyAuthenticationProviderFactory()),
            )
        }

        assertTrue(error.message.orEmpty().contains("auth provider 'test-key'"))
        assertContentEquals(charArrayOf('\u0000', '\u0000'), secret)
    }
}
