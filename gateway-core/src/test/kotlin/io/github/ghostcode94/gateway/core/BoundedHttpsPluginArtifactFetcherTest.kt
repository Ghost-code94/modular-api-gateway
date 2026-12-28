package io.github.ghostcode94.gateway.core

import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import java.util.Base64
import kotlin.io.path.createTempFile
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class BoundedHttpsPluginArtifactFetcherTest {
    @Test
    fun `sends basic authorization only to the initial artifact URL`() = withDestination { destination ->
        val artifact = "private-plugin".toByteArray()
        val transport = RecordingTransport(
            listOf(
                redirectResponse(
                    "https://github-registry-files.githubusercontent.com/private-plugin.jar",
                    CloseTrackingInputStream(ByteArray(0)),
                ),
                response(
                    statusCode = 200,
                    headers = mapOf("Content-Length" to listOf(artifact.size.toString())),
                    body = CloseTrackingInputStream(artifact),
                ),
            ),
        )
        val password = "test-package-token".toCharArray()

        BoundedHttpsPluginArtifactFetcher(transport).fetch(
            sourceUrl = URI("https://maven.pkg.github.com/example/plugin/plugin.jar"),
            destination = destination,
            maxBytes = 1_024,
            allowedRedirectHosts = setOf("github-registry-files.githubusercontent.com"),
            username = "example-user",
            password = password,
        )

        val expected = Base64.getEncoder().encodeToString("example-user:test-package-token".toByteArray())
        assertEquals(mapOf("Authorization" to "Basic $expected"), transport.requestHeaders[0])
        assertEquals(emptyMap(), transport.requestHeaders[1])
        assertContentEquals("test-package-token".toCharArray(), password)
        assertContentEquals(artifact, Files.readAllBytes(destination))
    }

    @Test
    fun `follows an explicitly allowed HTTPS redirect and preserves artifact bytes`() = withDestination { destination ->
        val redirectBody = CloseTrackingInputStream("redirect".toByteArray())
        val artifact = "plugin-artifact".toByteArray()
        val artifactBody = CloseTrackingInputStream(artifact)
        val transport = RecordingTransport(
            listOf(
                response(
                    statusCode = 302,
                    headers = mapOf(
                        "Location" to listOf(
                            "https://release-assets.githubusercontent.com/plugin.jar",
                        ),
                    ),
                    body = redirectBody,
                ),
                response(
                    statusCode = 200,
                    headers = mapOf("Content-Length" to listOf(artifact.size.toString())),
                    body = artifactBody,
                ),
            ),
        )

        BoundedHttpsPluginArtifactFetcher(transport).fetch(
            sourceUrl = URI("https://github.com/example/plugin/releases/download/v1/plugin.jar"),
            destination = destination,
            maxBytes = 1_024,
            allowedRedirectHosts = setOf("RELEASE-ASSETS.GITHUBUSERCONTENT.COM"),
        )

        assertContentEquals(artifact, Files.readAllBytes(destination))
        assertEquals(
            listOf(
                URI("https://github.com/example/plugin/releases/download/v1/plugin.jar"),
                URI("https://release-assets.githubusercontent.com/plugin.jar"),
            ),
            transport.requestedUris,
        )
        assertTrue(transport.timeouts.all { !it.isNegative && !it.isZero })
        assertTrue(redirectBody.closed)
        assertTrue(artifactBody.closed)
    }

    @Test
    fun `rejects redirects by default and closes the redirect response`() = withDestination { destination ->
        val body = CloseTrackingInputStream(ByteArray(0))
        val transport = RecordingTransport(
            listOf(
                redirectResponse("https://release-assets.githubusercontent.com/plugin.jar", body),
            ),
        )

        assertFailsWith<IllegalStateException> {
            BoundedHttpsPluginArtifactFetcher(transport).fetch(
                URI("https://github.com/example/plugin.jar"),
                destination,
                1_024,
            )
        }

        assertEquals(listOf(URI("https://github.com/example/plugin.jar")), transport.requestedUris)
        assertTrue(body.closed)
    }

    @Test
    fun `rejects a redirect to an unlisted host and closes the response`() = withDestination { destination ->
        val body = CloseTrackingInputStream(ByteArray(0))
        val transport = RecordingTransport(
            listOf(
                redirectResponse("https://untrusted.example/plugin.jar", body),
            ),
        )

        assertFailsWith<IllegalStateException> {
            BoundedHttpsPluginArtifactFetcher(transport).fetch(
                sourceUrl = URI("https://downloads.example/plugin.jar"),
                destination = destination,
                maxBytes = 1_024,
                allowedRedirectHosts = setOf("trusted.example"),
            )
        }

        assertEquals(1, transport.requestedUris.size)
        assertTrue(body.closed)
    }

    @Test
    fun `rejects an HTTP downgrade before issuing the redirected request`() = withDestination { destination ->
        val body = CloseTrackingInputStream(ByteArray(0))
        val transport = RecordingTransport(
            listOf(
                redirectResponse("http://release-assets.githubusercontent.com/plugin.jar", body),
            ),
        )

        assertFailsWith<IllegalStateException> {
            BoundedHttpsPluginArtifactFetcher(transport).fetch(
                sourceUrl = URI("https://github.com/example/plugin.jar"),
                destination = destination,
                maxBytes = 1_024,
                allowedRedirectHosts = setOf("release-assets.githubusercontent.com"),
            )
        }

        assertEquals(listOf(URI("https://github.com/example/plugin.jar")), transport.requestedUris)
        assertTrue(body.closed)
    }

    @Test
    fun `rejects a redirect loop and closes the response`() = withDestination { destination ->
        val body = CloseTrackingInputStream(ByteArray(0))
        val source = URI("https://downloads.example/plugin.jar")
        val transport = RecordingTransport(listOf(redirectResponse(source.toString(), body)))

        assertFailsWith<IllegalStateException> {
            BoundedHttpsPluginArtifactFetcher(transport).fetch(
                sourceUrl = source,
                destination = destination,
                maxBytes = 1_024,
                allowedRedirectHosts = setOf("downloads.example"),
            )
        }

        assertEquals(listOf(source), transport.requestedUris)
        assertTrue(body.closed)
    }

    @Test
    fun `stops after three redirects and closes every response`() = withDestination { destination ->
        val bodies = List(4) { CloseTrackingInputStream(ByteArray(0)) }
        val transport = RecordingTransport(
            listOf(
                redirectResponse("https://one.example/plugin.jar", bodies[0]),
                redirectResponse("https://two.example/plugin.jar", bodies[1]),
                redirectResponse("https://three.example/plugin.jar", bodies[2]),
                redirectResponse("https://four.example/plugin.jar", bodies[3]),
            ),
        )

        assertFailsWith<IllegalStateException> {
            BoundedHttpsPluginArtifactFetcher(transport).fetch(
                sourceUrl = URI("https://origin.example/plugin.jar"),
                destination = destination,
                maxBytes = 1_024,
                allowedRedirectHosts = setOf(
                    "one.example",
                    "two.example",
                    "three.example",
                    "four.example",
                ),
            )
        }

        assertEquals(
            listOf(
                URI("https://origin.example/plugin.jar"),
                URI("https://one.example/plugin.jar"),
                URI("https://two.example/plugin.jar"),
                URI("https://three.example/plugin.jar"),
            ),
            transport.requestedUris,
        )
        assertTrue(bodies.all { it.closed })
    }

    @Test
    fun `rejects an oversized declared artifact without reading it and closes the body`() =
        withDestination { destination ->
            val body = CloseTrackingInputStream("oversized".toByteArray())
            val transport = RecordingTransport(
                listOf(
                    response(
                        statusCode = 200,
                        headers = mapOf("Content-Length" to listOf("9")),
                        body = body,
                    ),
                ),
            )

            assertFailsWith<IllegalStateException> {
                BoundedHttpsPluginArtifactFetcher(transport).fetch(
                    URI("https://downloads.example/plugin.jar"),
                    destination,
                    8,
                )
            }

            assertEquals(0, body.bytesRead)
            assertTrue(body.closed)
        }

    @Test
    fun `bounds a streamed artifact when content length is absent and closes the body`() =
        withDestination { destination ->
            val body = CloseTrackingInputStream("123456789".toByteArray())
            val transport = RecordingTransport(
                listOf(response(statusCode = 200, body = body)),
            )

            assertFailsWith<IllegalStateException> {
                BoundedHttpsPluginArtifactFetcher(transport).fetch(
                    URI("https://downloads.example/plugin.jar"),
                    destination,
                    8,
                )
            }

            assertTrue(Files.size(destination) <= 8)
            assertTrue(body.bytesRead > 0)
            assertTrue(body.closed)
        }

    @Test
    fun `closes a stalled response body when the overall deadline expires`() = withDestination { destination ->
        val body = StalledInputStream()
        val transport = RecordingTransport(
            listOf(PluginHttpResponse(statusCode = 200, headers = emptyMap(), body = body)),
        )
        val started = System.nanoTime()

        assertFailsWith<IllegalStateException> {
            BoundedHttpsPluginArtifactFetcher(
                transport = transport,
                totalTimeout = Duration.ofMillis(100),
            ).fetch(
                URI("https://downloads.example/plugin.jar"),
                destination,
                1_024,
            )
        }

        assertTrue(Duration.ofNanos(System.nanoTime() - started) < Duration.ofSeconds(2))
        assertTrue(body.closed)
    }

    private fun response(
        statusCode: Int,
        headers: Map<String, List<String>> = emptyMap(),
        body: CloseTrackingInputStream,
    ): PluginHttpResponse = PluginHttpResponse(statusCode, headers, body)

    private fun redirectResponse(location: String, body: CloseTrackingInputStream): PluginHttpResponse =
        response(302, mapOf("Location" to listOf(location)), body)

    private inline fun withDestination(block: (Path) -> Unit) {
        val destination = createTempFile(prefix = "gateway-plugin-fetcher-", suffix = ".jar")
        try {
            block(destination)
        } finally {
            Files.deleteIfExists(destination)
        }
    }

    private class RecordingTransport(
        private val responses: List<PluginHttpResponse>,
    ) : PluginHttpTransport {
        val requestedUris = mutableListOf<URI>()
        val timeouts = mutableListOf<Duration>()
        val requestHeaders = mutableListOf<Map<String, String>>()

        override fun send(
            sourceUrl: URI,
            timeout: Duration,
            requestHeaders: Map<String, String>,
        ): PluginHttpResponse {
            requestedUris += sourceUrl
            timeouts += timeout
            this.requestHeaders += requestHeaders
            return responses.getOrElse(requestedUris.lastIndex) {
                error("unexpected request for $sourceUrl")
            }
        }
    }

    private class CloseTrackingInputStream(bytes: ByteArray) : ByteArrayInputStream(bytes) {
        var closed: Boolean = false
            private set
        var bytesRead: Int = 0
            private set

        override fun read(): Int = super.read().also { value ->
            if (value >= 0) bytesRead++
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int =
            super.read(target, offset, length).also { count ->
                if (count > 0) bytesRead += count
            }

        override fun close() {
            closed = true
            super.close()
        }
    }

    private class StalledInputStream : InputStream() {
        private val released = java.util.concurrent.CountDownLatch(1)

        @Volatile
        var closed: Boolean = false
            private set

        override fun read(): Int {
            released.await()
            if (closed) throw IOException("closed")
            return -1
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int = read()

        override fun close() {
            closed = true
            released.countDown()
        }
    }
}
