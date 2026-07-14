package io.github.ghostcode94.gateway.core

import io.github.ghostcode94.gateway.config.GatewayConfig
import io.github.ghostcode94.gateway.config.HostNormalizer
import io.github.ghostcode94.gateway.config.PathCanonicalizer
import io.github.ghostcode94.gateway.config.RouteConfig
import java.net.URI

data class IncomingRouteRequest(
    val method: String,
    val host: String,
    val path: String,
)

data class ResolvedRoute(
    val route: RouteConfig,
    val upstreamBaseUri: URI,
    val upstreamPath: String,
) {
    fun targetUrl(rawQuery: String?): String {
        val basePath = upstreamBaseUri.rawPath.orEmpty().trimEnd('/')
        val encodedUpstreamPath = URI(null, null, upstreamPath, null).toASCIIString()
        val path = if (upstreamPath == "/") "$basePath/" else "$basePath$encodedUpstreamPath"
        val base = "${upstreamBaseUri.scheme}://${upstreamBaseUri.rawAuthority}${path.ifBlank { "/" }}"
        val target = if (rawQuery.isNullOrEmpty()) base else "$base?$rawQuery"
        return URI(target).toASCIIString()
    }
}

class RouteTable(config: GatewayConfig) {
    private data class CompiledRoute(
        val route: RouteConfig,
        val hosts: Set<String>,
        val methods: Set<String>,
        val upstreamBaseUri: URI,
    )

    private val routes = config.routes
        .map { route ->
            CompiledRoute(
                route = route,
                hosts = route.match.hosts.mapNotNull(HostNormalizer::normalize).toSet(),
                methods = route.match.methods.map { it.uppercase() }.toSet(),
                upstreamBaseUri = URI(route.upstream.url),
            )
        }
        .sortedByDescending { it.route.match.pathPrefix.length }

    private val managementHosts = config.management.hosts.mapNotNull(HostNormalizer::normalize).toSet()

    private val acceptedHosts = buildSet {
        addAll(managementHosts)
        routes.forEach { addAll(it.hosts) }
    }

    fun acceptsHost(rawHost: String): Boolean = HostNormalizer.normalize(rawHost) in acceptedHosts

    fun acceptsManagementHost(rawHost: String): Boolean = HostNormalizer.normalize(rawHost) in managementHosts

    fun resolve(request: IncomingRouteRequest): ResolvedRoute? {
        val host = HostNormalizer.normalize(request.host) ?: return null
        val method = request.method.uppercase()
        val path = PathCanonicalizer.canonicalize(request.path) ?: return null
        val compiled = routes.firstOrNull {
            host in it.hosts &&
                method in it.methods &&
                pathMatches(path, it.route.match.pathPrefix)
        } ?: return null

        val upstreamPath = if (compiled.route.upstream.stripPrefix) {
            path.removePrefix(compiled.route.match.pathPrefix).ifBlank { "/" }.let {
                if (it.startsWith('/')) it else "/$it"
            }
        } else {
            path
        }

        return ResolvedRoute(compiled.route, compiled.upstreamBaseUri, upstreamPath)
    }

    private fun pathMatches(path: String, prefix: String): Boolean =
        prefix == "/" || path == prefix || path.startsWith("$prefix/")
}
