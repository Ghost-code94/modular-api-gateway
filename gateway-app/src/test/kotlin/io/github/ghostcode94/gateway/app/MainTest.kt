package io.github.ghostcode94.gateway.app

import kotlin.test.Test
import kotlin.test.assertEquals

class MainTest {
    @Test
    fun `named argument takes precedence over positional and environment paths`() {
        val path = resolveConfigPath(
            arrayOf("positional.yaml", "--config=named.yaml"),
            mapOf("GATEWAY_CONFIG" to "environment.yaml"),
        )

        assertEquals("named.yaml", path.toString())
    }

    @Test
    fun `falls back through positional environment and default paths`() {
        assertEquals("positional.yaml", resolveConfigPath(arrayOf("positional.yaml"), emptyMap()).toString())
        assertEquals(
            "environment.yaml",
            resolveConfigPath(emptyArray(), mapOf("GATEWAY_CONFIG" to "environment.yaml")).toString(),
        )
        assertEquals("config/gateway.yaml", resolveConfigPath(emptyArray(), emptyMap()).toString())
    }
}
