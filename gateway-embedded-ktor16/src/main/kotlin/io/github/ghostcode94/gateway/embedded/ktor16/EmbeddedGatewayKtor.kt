package io.github.ghostcode94.gateway.embedded.ktor16

import io.github.ghostcode94.gateway.config.NormalizedAuthority
import io.github.ghostcode94.gateway.config.PathCanonicalizer
import io.github.ghostcode94.gateway.config.RawQueryValidator
import io.github.ghostcode94.gateway.config.WebSocketOriginNormalizer
import io.github.ghostcode94.gateway.core.IncomingRouteRequest
import io.github.ghostcode94.gateway.core.ResolvedRoute
import io.github.ghostcode94.gateway.core.RouteRateLimitOutcome
import io.github.ghostcode94.gateway.core.enforceRouteRateLimits
import io.github.ghostcode94.gateway.spi.AuthenticationResult
import io.github.ghostcode94.gateway.spi.Identity
import io.github.ghostcode94.gateway.spi.RequestMetadata
import io.github.ghostcode94.gateway.spi.SessionClearRequest
import io.github.ghostcode94.gateway.spi.SessionClearResult
import io.github.ghostcode94.gateway.spi.SessionIssueRequest
import io.github.ghostcode94.gateway.spi.SessionIssueResult
import io.github.ghostcode94.gateway.spi.SessionOperations
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.ApplicationStarted
import io.ktor.server.application.ApplicationStopping
import io.ktor.server.application.call
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.queryString
import io.ktor.server.response.respondText
import io.ktor.util.AttributeKey
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.atomic.AtomicBoolean

val EmbeddedGatewayIdentityKey = AttributeKey<Identity>("embedded-gateway-authenticated-identity")
val EmbeddedGatewayRouteKey = AttributeKey<String>("embedded-gateway-route-id")
val EmbeddedGatewayAdmittedKey = AttributeKey<Boolean>("embedded-gateway-admitted")

fun ApplicationCall.embeddedGatewayAdmitted(): Boolean =
    attributes.getOrNull(EmbeddedGatewayAdmittedKey) == true

fun ApplicationCall.embeddedGatewayIdentity(): Identity? =
    attributes.getOrNull(EmbeddedGatewayIdentityKey)

suspend fun ApplicationCall.issueEmbeddedGatewaySession(
    operations: SessionOperations,
    identity: Identity,
): SessionIssueResult {
    val result = operations.issue(
        SessionIssueRequest(
            identity = identity,
            cookieHeaders = sessionCookieHeaders(),
        ),
    )
    if (result is SessionIssueResult.Issued) appendSetCookieHeaders(result.setCookieHeaders)
    return result
}

suspend fun ApplicationCall.clearEmbeddedGatewaySession(
    operations: SessionOperations,
): SessionClearResult {
    val result = operations.clear(SessionClearRequest(cookieHeaders = sessionCookieHeaders()))
    when (result) {
        is SessionClearResult.Cleared -> appendSetCookieHeaders(result.setCookieHeaders)
        is SessionClearResult.InvalidCredential -> appendSetCookieHeaders(result.setCookieHeaders)
        is SessionClearResult.Missing -> appendSetCookieHeaders(result.setCookieHeaders)
        is SessionClearResult.Unavailable -> Unit
    }
    return result
}

fun ApplicationCall.expireEmbeddedGatewaySessionCookies(operations: SessionOperations) {
    appendSetCookieHeaders(operations.expireCookies())
}

fun Application.installEmbeddedGateway(
    runtime: EmbeddedGatewayRuntime,
    originExtractor: EmbeddedRequestOriginExtractor = Http1EmbeddedRequestOriginExtractor,
) {
    val closed = AtomicBoolean()
    environment.monitor.subscribe(ApplicationStopping) {
        if (closed.compareAndSet(false, true)) runtime.close()
    }
    environment.monitor.subscribe(ApplicationStarted) {
        if (!closed.get()) {
            Runtime.getRuntime().addShutdownHook(Thread {
                if (closed.compareAndSet(false, true)) runtime.close()
            })
        }
    }

    intercept(ApplicationCallPipeline.Plugins) {
        runtime.config.security.responseHeaders.forEach { (name, value) ->
            call.appendResponseHeaderIfMutable(name, value)
        }

        when (val decision = admitEmbeddedGatewayRequest(call, runtime, originExtractor)) {
            EmbeddedGatewayDecision.Proceed -> proceed()
            EmbeddedGatewayDecision.Stop -> {
                finish()
                return@intercept
            }
        }
    }
}

private fun ApplicationCall.sessionCookieHeaders(): List<String> =
    request.headers.getAll(HttpHeaders.Cookie).orEmpty()

private fun ApplicationCall.appendSetCookieHeaders(headers: List<String>) {
    headers.forEach { header ->
        appendResponseHeaderIfMutable(HttpHeaders.SetCookie, header)
    }
}

private fun ApplicationCall.appendResponseHeaderIfMutable(name: String, value: String) {
    if (!response.isCommitted && !response.isSent) {
        response.headers.append(name, value, safeOnly = false)
    }
}

internal enum class EmbeddedGatewayDecision {
    Proceed,
    Stop,
}

internal suspend fun admitEmbeddedGatewayRequest(
    call: ApplicationCall,
    runtime: EmbeddedGatewayRuntime,
    originExtractor: EmbeddedRequestOriginExtractor,
): EmbeddedGatewayDecision {
    val origin = originExtractor.extract(call)?.let { extracted ->
        runtime.config.server.externalScheme?.let { extracted.copy(scheme = it) } ?: extracted
    }
    if (origin == null) {
        call.respondGatewayError(HttpStatusCode.BadRequest, "invalid_request_authority")
        return EmbeddedGatewayDecision.Stop
    }

    val path = PathCanonicalizer.canonicalize(call.request.path())
    if (path == null) {
        call.respondGatewayError(HttpStatusCode.BadRequest, "invalid_request_path")
        return EmbeddedGatewayDecision.Stop
    }
    val rawQuery = call.request.queryString()
    if (!RawQueryValidator.isValid(rawQuery)) {
        call.respondGatewayError(HttpStatusCode.BadRequest, "invalid_request_query")
        return EmbeddedGatewayDecision.Stop
    }

    if (path == runtime.config.management.livePath || path == runtime.config.management.readyPath) {
        return handleManagement(call, runtime, origin.authority, path)
    }

    if (!runtime.routeTable.acceptsHost(origin.authority.host)) {
        call.respondGatewayError(HttpStatusCode(421, "Misdirected Request"), "unrecognized_host")
        return EmbeddedGatewayDecision.Stop
    }

    val resolved = runtime.routeTable.resolve(
        IncomingRouteRequest(
            method = call.request.httpMethod.value,
            host = origin.authority.host,
            path = path,
        ),
    )
    if (resolved == null) {
        call.respondGatewayError(HttpStatusCode.NotFound, "route_not_found")
        return EmbeddedGatewayDecision.Stop
    }

    val websocketUpgrade = call.isWebSocketUpgradeCandidate()
    if (websocketUpgrade && !resolved.route.upstream.websocket) {
        call.respondGatewayError(HttpStatusCode.NotFound, "websocket_route_not_found")
        return EmbeddedGatewayDecision.Stop
    }
    if (!websocketUpgrade && resolved.route.upstream.websocket) {
        call.respondGatewayError(HttpStatusCode.UpgradeRequired, "websocket_upgrade_required")
        return EmbeddedGatewayDecision.Stop
    }
    if (websocketUpgrade && !isAllowedWebSocketOrigin(call, resolved)) {
        call.respondGatewayError(HttpStatusCode.Forbidden, "websocket_origin_forbidden")
        return EmbeddedGatewayDecision.Stop
    }

    val clientAddress = call.effectiveClientAddress(runtime.config.server.trustedProxyClientIpHeader)
    if (clientAddress == null) {
        call.respondGatewayError(HttpStatusCode.BadRequest, "invalid_client_address")
        return EmbeddedGatewayDecision.Stop
    }

    val contentLength = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
    if (contentLength != null && contentLength > runtime.config.security.maxRequestBodyBytes) {
        call.respondGatewayError(HttpStatusCode.PayloadTooLarge, "request_body_too_large")
        return EmbeddedGatewayDecision.Stop
    }

    val authProvider = resolved.route.policies.auth
    if (authProvider != "anonymous") {
        val provider = runtime.components.authenticationProviders[authProvider]
            ?: error("Validated authentication provider '$authProvider' is not installed")
        when (val result = provider.authenticator.authenticate(call.toRequestMetadata(path, origin.authority, clientAddress))) {
            is AuthenticationResult.Authenticated -> {
                call.attributes.put(EmbeddedGatewayIdentityKey, result.identity)
            }
            AuthenticationResult.MissingCredentials -> {
                provider.challenge?.let { challenge ->
                    call.appendResponseHeaderIfMutable(HttpHeaders.WWWAuthenticate, challenge)
                }
                call.respondGatewayError(HttpStatusCode.Unauthorized, "authentication_required")
                return EmbeddedGatewayDecision.Stop
            }
            AuthenticationResult.InvalidCredentials -> {
                provider.sessionOperations?.let { call.expireEmbeddedGatewaySessionCookies(it) }
                provider.challenge?.let { challenge ->
                    call.appendResponseHeaderIfMutable(HttpHeaders.WWWAuthenticate, challenge)
                }
                call.respondGatewayError(HttpStatusCode.Unauthorized, "authentication_required")
                return EmbeddedGatewayDecision.Stop
            }
            is AuthenticationResult.Forbidden -> {
                call.respondGatewayError(HttpStatusCode.Forbidden, "authentication_forbidden")
                return EmbeddedGatewayDecision.Stop
            }
            is AuthenticationResult.Unavailable -> {
                call.respondGatewayError(HttpStatusCode.ServiceUnavailable, "authentication_unavailable")
                return EmbeddedGatewayDecision.Stop
            }
        }
    }

    when (val outcome = enforceRouteRateLimits(
        policies = resolved.route.policies.rateLimits,
        clientAddress = clientAddress,
        identity = call.embeddedGatewayIdentity(),
        rateLimiters = runtime.components.rateLimiters,
    )) {
        RouteRateLimitOutcome.Allowed -> Unit
        is RouteRateLimitOutcome.Rejected -> {
            call.appendResponseHeaderIfMutable(HttpHeaders.CacheControl, "no-store")
            call.appendResponseHeaderIfMutable(HttpHeaders.RetryAfter, outcome.retryAfterSeconds.toString())
            call.respondGatewayError(HttpStatusCode.TooManyRequests, "rate_limit_exceeded")
            return EmbeddedGatewayDecision.Stop
        }
        RouteRateLimitOutcome.Unavailable -> {
            call.appendResponseHeaderIfMutable(HttpHeaders.CacheControl, "no-store")
            call.respondGatewayError(HttpStatusCode.ServiceUnavailable, "rate_limit_unavailable")
            return EmbeddedGatewayDecision.Stop
        }
    }

    call.attributes.put(EmbeddedGatewayRouteKey, resolved.route.id)
    call.attributes.put(EmbeddedGatewayAdmittedKey, true)
    return EmbeddedGatewayDecision.Proceed
}

private suspend fun handleManagement(
    call: ApplicationCall,
    runtime: EmbeddedGatewayRuntime,
    authority: NormalizedAuthority,
    path: String,
): EmbeddedGatewayDecision {
    if (!runtime.routeTable.acceptsManagementHost(authority.host)) {
        call.respondGatewayError(HttpStatusCode(421, "Misdirected Request"), "unrecognized_host")
        return EmbeddedGatewayDecision.Stop
    }
    if (path == runtime.config.management.livePath) {
        call.respondText(
            text = "{\"status\":\"UP\"}",
            contentType = ContentType.Application.Json,
            status = HttpStatusCode.OK,
        )
        return EmbeddedGatewayDecision.Stop
    }

    val readiness = runtime.components.healthRegistry.readiness()
    val status = if (readiness.ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
    call.respondText(
        text = "{\"status\":\"${readiness.status.name}\",\"checks\":${readiness.checks.size}}",
        contentType = ContentType.Application.Json,
        status = status,
    )
    return EmbeddedGatewayDecision.Stop
}

private fun isAllowedWebSocketOrigin(call: ApplicationCall, resolved: ResolvedRoute): Boolean {
    val originValues = call.request.headers.getAll(HttpHeaders.Origin).orEmpty()
    val requestOrigin = originValues.singleOrNull()?.let(WebSocketOriginNormalizer::normalize)
    val allowedOrigins = resolved.route.upstream.websocketOrigins
        .mapNotNull(WebSocketOriginNormalizer::normalize)
        .toSet()
    val originIsConnectionNominated = "origin" in connectionNominatedHeaders(call.request.headers)
    return requestOrigin != null && requestOrigin in allowedOrigins && !originIsConnectionNominated
}

internal fun ApplicationCall.toRequestMetadata(
    canonicalPath: String,
    authority: NormalizedAuthority,
    clientAddress: String,
): RequestMetadata = RequestMetadata(
    method = request.httpMethod.value.uppercase(),
    host = authority.host,
    path = canonicalPath,
    headers = request.headers.names().associateWith { name -> request.headers.getAll(name).orEmpty() },
    clientAddress = clientAddress,
)

internal fun ApplicationCall.effectiveClientAddress(trustedProxyHeader: String?): String? {
    if (trustedProxyHeader == null) return request.local.remoteHost
    val values = request.headers.getAll(trustedProxyHeader).orEmpty()
    if (values.size != 1) return null
    return normalizeIpLiteral(values.single().trim())
}

private fun ApplicationCall.isWebSocketUpgradeCandidate(): Boolean {
    if (request.httpMethod != HttpMethod.Get) return false
    val upgrades = request.headers.getAll(HttpHeaders.Upgrade).orEmpty()
    val hasWebSocketUpgrade = upgrades.singleOrNull()?.equals("websocket", ignoreCase = true) == true
    val hasWebSocketKey = request.headers[HttpHeaders.SecWebSocketKey] != null
    return (hasWebSocketUpgrade || hasWebSocketKey) && "upgrade" in connectionNominatedHeaders(request.headers)
}

private fun connectionNominatedHeaders(headers: io.ktor.http.Headers): Set<String> =
    headers.getAll(HttpHeaders.Connection)
        .orEmpty()
        .flatMap { value -> value.split(',') }
        .map { it.trim().lowercase() }
        .filter(String::isNotEmpty)
        .toSet()

private fun normalizeIpLiteral(value: String): String? {
    val ipv4Parts = value.split('.')
    if (ipv4Parts.size == 4) {
        val octets = ipv4Parts.map { part ->
            if (part.isEmpty() || !part.all(Char::isDigit) || (part.length > 1 && part.startsWith('0'))) {
                return null
            }
            part.toIntOrNull()?.takeIf { it in 0..255 } ?: return null
        }
        return octets.joinToString(".")
    }
    if (':' !in value || value.any { it !in "0123456789abcdefABCDEF:" }) return null
    val address = runCatching { InetAddress.getByName(value) }.getOrNull() as? Inet6Address ?: return null
    return address.hostAddress.lowercase()
}

internal suspend fun ApplicationCall.respondGatewayError(status: HttpStatusCode, code: String) {
    respondText(
        text = "{\"error\":\"$code\"}",
        contentType = ContentType.Application.Json,
        status = status,
    )
}
