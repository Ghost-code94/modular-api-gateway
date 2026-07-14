package io.github.ghostcode94.gateway.config

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PathCanonicalizerTest {
    @Test
    fun `canonicalizes unreserved escapes while preserving valid data escapes`() {
        assertEquals("/admin/a b/é", PathCanonicalizer.canonicalize("/%61dmin/a%20b/%c3%a9"))
        assertEquals("/café", PathCanonicalizer.canonicalize("/cafe%CC%81"))
        assertEquals("/users:admin", PathCanonicalizer.canonicalize("/users%3Aadmin"))
    }

    @Test
    fun `rejects ambiguous or malformed paths`() {
        listOf(
            "/%2fadmin",
            "/%5cadmin",
            "/%25%32%66admin",
            "/%2e/admin",
            "/admin/../public",
            "/admin//users",
            "/admin\\users",
            "/admin;role=user",
            "/admin%3Fdebug",
            "/admin%2A",
            "/%C0%AFadmin",
            "/log%C2%85break",
            "/log%E2%80%A8break",
            "/log%E2%80%A9break",
            "/log%E2%80%AEtxt",
            "/log%E2%81%A6txt",
            "/bad%2",
            "/bad%xx",
        ).forEach { path -> assertNull(PathCanonicalizer.canonicalize(path), path) }
    }
}
