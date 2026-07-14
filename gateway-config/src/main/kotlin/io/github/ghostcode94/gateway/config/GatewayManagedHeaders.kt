package io.github.ghostcode94.gateway.config

/** Header names whose ownership is fixed by the proxy runtime. */
object GatewayManagedHeaders {
    val webSocketHandshake: Set<String> = setOf(
        "sec-websocket-accept",
        "sec-websocket-extensions",
        "sec-websocket-key",
        "sec-websocket-protocol",
        "sec-websocket-version",
    )

    val hopByHop: Set<String> = setOf(
        "connection",
        "keep-alive",
        "proxy-authenticate",
        "proxy-authorization",
        "proxy-connection",
        "te",
        "trailer",
        "transfer-encoding",
        "upgrade",
    )

    val requestOnly: Set<String> = setOf(
        "content-length",
        "cf-connecting-ip",
        "cf-connecting-ipv6",
        "fastly-client-ip",
        "fly-client-ip",
        "host",
        "proxy",
        "forwarded",
        "true-client-ip",
        "x-client-ip",
        "x-cluster-client-ip",
        "x-envoy-external-address",
        "x-forwarded-for",
        "x-forwarded-host",
        "x-forwarded-port",
        "x-forwarded-proto",
        "x-request-id",
        "x-http-method",
        "x-http-method-override",
        "x-method-override",
        "x-original-uri",
        "x-original-url",
        "x-real-ip",
        "x-rewrite-url",
    ) + webSocketHandshake

    val response: Set<String> = hopByHop + webSocketHandshake + setOf(
        "content-length",
        "content-type",
        "x-request-id",
    )

    fun isForbiddenCredentialHeader(name: String): Boolean {
        val normalized = name.lowercase()
        return normalized in response ||
            normalized in requestOnly ||
            normalized.startsWith("x-forwarded-")
    }
}
