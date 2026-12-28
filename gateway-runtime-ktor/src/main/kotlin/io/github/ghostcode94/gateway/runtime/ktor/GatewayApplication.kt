package io.github.ghostcode94.gateway.runtime.ktor

import io.github.ghostcode94.gateway.core.IncomingRouteRequest
import io.github.ghostcode94.gateway.core.ResolvedRoute
import io.github.ghostcode94.gateway.core.RouteRateLimitOutcome
import io.github.ghostcode94.gateway.core.enforceRouteRateLimits
import io.github.ghostcode94.gateway.config.PathCanonicalizer
import io.github.ghostcode94.gateway.config.RawQueryValidator
import io.github.ghostcode94.gateway.config.NormalizedAuthority
import io.github.ghostcode94.gateway.config.WebSocketOriginNormalizer
import io.github.ghostcode94.gateway.spi.AuthenticationProviderBinding
import io.github.ghostcode94.gateway.spi.AuthenticationResult
import io.github.ghostcode94.gateway.spi.CredentialDisposition
import io.github.ghostcode94.gateway.spi.Identity
import io.github.ghostcode94.gateway.spi.RequestMetadata
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.engine.cio.FailToConnectException
import io.ktor.client.plugins.timeout
import io.ktor.client.request.headers
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.ContentType
import io.ktor.http.Headers
import io.ktor.http.HeadersBuilder
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.OutgoingContent
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.plugins.PayloadTooLargeException
import io.ktor.server.plugins.BadRequestException
import io.ktor.server.plugins.bodylimit.RequestBodyLimit
import io.ktor.server.plugins.callid.CallId
import io.ktor.server.plugins.callid.callId
import io.ktor.server.plugins.statuspages.StatusPages
import io.ktor.server.request.header
import io.ktor.server.request.httpMethod
import io.ktor.server.request.path
import io.ktor.server.request.queryString
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.head
import io.ktor.server.routing.options
import io.ktor.server.routing.patch
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.routing.routing
import io.ktor.server.websocket.WebSockets
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.toByteArray
import io.ktor.util.AttributeKey
import io.ktor.websocket.ChannelOverflow
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.ConnectException
import java.net.Inet6Address
import java.net.InetAddress
import java.util.UUID
import java.util.concurrent.CancellationException

private val requestIdPattern = Regex("^[A-Za-z0-9._:-]{8,128}$")
private val misdirectedRequest = HttpStatusCode(421, "Misdirected Request")
private val trustedOriginKey = AttributeKey<OriginExtraction>("gateway-trusted-origin")
val GatewayIdentityKey = AttributeKey<Identity>("gateway-authenticated-identity")

private data class OriginExtraction(val origin: TrustedRequestOrigin?)

internal enum class GatewayTransport {
    HTTP,
    WEBSOCKET,
}

internal data class AdmittedGatewayRequest(
    val path: String,
    val rawQuery: String,
    val origin: TrustedRequestOrigin,
    val resolved: ResolvedRoute,
    val clientAddress: String,
)

internal data class GatewayAdmissionResult(
    val request: AdmittedGatewayRequest?,
    val routeId: String,
    val logPath: String,
)

fun Application.installGateway(
    runtime: GatewayRuntime,
    originExtractor: RequestOriginExtractor = Http1RequestOriginExtractor,
) {
    val log = LoggerFactory.getLogger("modular.gateway.http")

    install(CallId) {
        retrieveFromHeader("X-Request-ID")
        verify { requestIdPattern.matches(it) }
        generate { UUID.randomUUID().toString() }
        replyToHeader("X-Request-ID")
    }

    install(StatusPages) {
        exception<CancellationException> { _, cause -> throw cause }
        exception<WebSocketAdmissionRejectedException> { _, _ -> }
        exception<PayloadTooLargeException> { call, _ ->
            call.respondError(HttpStatusCode.PayloadTooLarge, "request_body_too_large")
        }
        exception<BadRequestException> { call, _ ->
            call.respondError(HttpStatusCode.BadRequest, "invalid_request_target")
        }
        exception<Throwable> { call, cause ->
            log.error(
                "gateway.request.failed requestId={} type={}",
                call.callId ?: "unknown",
                cause::class.qualifiedName ?: "Throwable",
            )
            if (call.response.status() == null) {
                call.respondError(HttpStatusCode.InternalServerError, "internal_error")
            }
        }
    }

    install(RequestBodyLimit) {
        bodyLimit { runtime.config.security.maxRequestBodyBytes }
    }

    if (runtime.config.routes.any { it.upstream.websocket }) {
        install(WebSockets) {
            pingPeriodMillis = 30_000
            timeoutMillis = 15_000
            maxFrameSize = runtime.config.security.maxWebSocketFrameBytes
            masking = false
            channels {
                incoming = bounded(
                    runtime.config.security.webSocketFrameQueueCapacity,
                    ChannelOverflow.SUSPEND,
                )
                outgoing = bounded(
                    runtime.config.security.webSocketFrameQueueCapacity,
                    ChannelOverflow.SUSPEND,
                )
            }
        }
    }

    intercept(io.ktor.server.application.ApplicationCallPipeline.Plugins) {
        if (!call.attributes.contains(trustedOriginKey)) {
            val extracted = originExtractor.extract(call)?.let { origin ->
                runtime.config.server.externalScheme?.let { origin.copy(scheme = it) } ?: origin
            }
            call.attributes.put(trustedOriginKey, OriginExtraction(extracted))
        }
        runtime.config.security.responseHeaders.forEach { (name, value) ->
            call.response.headers.append(name, value, safeOnly = false)
        }
        proceed()
    }

    routing {
        get(runtime.config.management.livePath) {
            val authority = call.trustedOrigin()?.authority
                ?: return@get call.respondError(HttpStatusCode.BadRequest, "invalid_request_authority")
            if (!runtime.routeTable.acceptsManagementHost(authority.host)) {
                return@get call.respondError(misdirectedRequest, "unrecognized_host")
            }
            call.respondText(
                text = "{\"status\":\"UP\"}",
                contentType = ContentType.Application.Json,
                status = HttpStatusCode.OK,
            )
        }

        get(runtime.config.management.readyPath) {
            val authority = call.trustedOrigin()?.authority
                ?: return@get call.respondError(HttpStatusCode.BadRequest, "invalid_request_authority")
            if (!runtime.routeTable.acceptsManagementHost(authority.host)) {
                return@get call.respondError(misdirectedRequest, "unrecognized_host")
            }
            val readiness = runtime.components.healthRegistry.readiness()
            val status = if (readiness.ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable
            call.respondText(
                text = "{\"status\":\"${readiness.status.name}\",\"checks\":${readiness.checks.size}}",
                contentType = ContentType.Application.Json,
                status = status,
            )
        }

        if (runtime.config.routes.any { it.upstream.websocket }) {
            installWebSocketProxyHandler("/", runtime)
            installWebSocketProxyHandler("/{path...}", runtime)
        }
        installHttpProxyHandlers("/", runtime, log)
        installHttpProxyHandlers("/{path...}", runtime, log)
    }
}

private suspend fun proxy(
    call: ApplicationCall,
    runtime: GatewayRuntime,
    log: org.slf4j.Logger,
) {
    val startedAt = System.nanoTime()
    var routeId = "unresolved"
    var logPath = "[invalid]"
    try {
        val admission = admitGatewayRequest(call, runtime, GatewayTransport.HTTP)
        routeId = admission.routeId
        logPath = admission.logPath
        val admitted = admission.request ?: return

        val response = forward(
            call,
            admitted.resolved,
            admitted.rawQuery,
            admitted.origin,
            admitted.clientAddress,
            runtime,
        )
        call.respond(
            ProxyResponseContent(
                upstream = response,
                body = response.bodyAsChannel(),
                configuredResponseHeaders = runtime.config.security.responseHeaders.keys,
            ),
        )
    } catch (_: HttpRequestTimeoutException) {
        call.respondError(HttpStatusCode.GatewayTimeout, "upstream_timeout")
    } catch (_: ConnectTimeoutException) {
        call.respondError(HttpStatusCode.GatewayTimeout, "upstream_timeout")
    } catch (_: PayloadTooLargeException) {
        call.respondError(HttpStatusCode.PayloadTooLarge, "request_body_too_large")
    } catch (_: FailToConnectException) {
        call.respondError(HttpStatusCode.BadGateway, "upstream_unavailable")
    } catch (_: ConnectException) {
        call.respondError(HttpStatusCode.BadGateway, "upstream_unavailable")
    } catch (_: IOException) {
        call.respondError(HttpStatusCode.BadGateway, "upstream_io_error")
    } finally {
        val durationMillis = (System.nanoTime() - startedAt) / 1_000_000
        log.info(
            "gateway.request.completed requestId={} routeId={} method={} path={} status={} durationMs={}",
            call.callId ?: "unknown",
            routeId,
            call.request.httpMethod.value,
            logPath,
            call.response.status()?.value ?: 0,
            durationMillis,
        )
    }
}

internal suspend fun admitGatewayRequest(
    call: ApplicationCall,
    runtime: GatewayRuntime,
    transport: GatewayTransport,
): GatewayAdmissionResult {
    val path = PathCanonicalizer.canonicalize(call.request.path())
    if (path == null) {
        call.respondError(HttpStatusCode.BadRequest, "invalid_request_path")
        return GatewayAdmissionResult(null, "unresolved", "[invalid]")
    }
    val rawQuery = call.request.queryString()
    if (!RawQueryValidator.isValid(rawQuery)) {
        call.respondError(HttpStatusCode.BadRequest, "invalid_request_query")
        return GatewayAdmissionResult(null, "unresolved", path)
    }

    val origin = call.trustedOrigin()
    if (origin == null) {
        call.respondError(HttpStatusCode.BadRequest, "invalid_request_authority")
        return GatewayAdmissionResult(null, "unresolved", path)
    }
    val authority = origin.authority
    if (!runtime.routeTable.acceptsHost(authority.host)) {
        call.respondError(misdirectedRequest, "unrecognized_host")
        return GatewayAdmissionResult(null, "unresolved", path)
    }

    val resolved = runtime.routeTable.resolve(
        IncomingRouteRequest(
            method = call.request.httpMethod.value,
            host = authority.host,
            path = path,
        ),
    )
    if (resolved == null) {
        call.respondError(HttpStatusCode.NotFound, "route_not_found")
        return GatewayAdmissionResult(null, "unresolved", path)
    }
    val routeId = resolved.route.id
    if (transport == GatewayTransport.WEBSOCKET && !resolved.route.upstream.websocket) {
        call.respondError(HttpStatusCode.NotFound, "websocket_route_not_found")
        return GatewayAdmissionResult(null, routeId, path)
    }
    if (transport == GatewayTransport.HTTP && resolved.route.upstream.websocket) {
        call.respondError(HttpStatusCode.UpgradeRequired, "websocket_upgrade_required")
        return GatewayAdmissionResult(null, routeId, path)
    }
    if (transport == GatewayTransport.WEBSOCKET) {
        val originValues = call.request.headers.getAll(HttpHeaders.Origin).orEmpty()
        val requestOrigin = originValues.singleOrNull()?.let(WebSocketOriginNormalizer::normalize)
        val allowedOrigins = resolved.route.upstream.websocketOrigins
            .mapNotNull(WebSocketOriginNormalizer::normalize)
            .toSet()
        val originIsConnectionNominated =
            "origin" in HeaderSanitizer.connectionNominatedHeaders(call.request.headers)
        if (requestOrigin == null || requestOrigin !in allowedOrigins || originIsConnectionNominated) {
            call.respondError(HttpStatusCode.Forbidden, "websocket_origin_forbidden")
            return GatewayAdmissionResult(null, routeId, path)
        }
    }

    val clientAddress = call.effectiveClientAddress(runtime.config.server.trustedProxyClientIpHeader)
    if (clientAddress == null) {
        call.respondError(HttpStatusCode.BadRequest, "invalid_client_address")
        return GatewayAdmissionResult(null, routeId, path)
    }

    if (transport == GatewayTransport.HTTP) {
        val contentLength = call.request.header(HttpHeaders.ContentLength)?.toLongOrNull()
        if (contentLength != null && contentLength > runtime.config.security.maxRequestBodyBytes) {
            call.respondError(HttpStatusCode.PayloadTooLarge, "request_body_too_large")
            return GatewayAdmissionResult(null, routeId, path)
        }
    }

    val authProvider = resolved.route.policies.auth
    if (authProvider != "anonymous") {
        val provider = runtime.components.authenticationProviders[authProvider]
            ?: error("Validated authentication provider '$authProvider' is not installed")
        when (val result = provider.authenticator.authenticate(
            call.toRequestMetadata(path, authority, clientAddress),
        )) {
            is AuthenticationResult.Authenticated -> call.attributes.put(GatewayIdentityKey, result.identity)
            AuthenticationResult.MissingCredentials -> {
                provider.challenge?.let { challenge ->
                    call.response.headers.append(HttpHeaders.WWWAuthenticate, challenge)
                }
                call.respondError(HttpStatusCode.Unauthorized, "authentication_required")
                return GatewayAdmissionResult(null, routeId, path)
            }
            AuthenticationResult.InvalidCredentials -> {
                call.expireProviderCookies(provider)
                provider.challenge?.let { challenge ->
                    call.response.headers.append(HttpHeaders.WWWAuthenticate, challenge)
                }
                call.respondError(HttpStatusCode.Unauthorized, "authentication_required")
                return GatewayAdmissionResult(null, routeId, path)
            }
            is AuthenticationResult.Forbidden -> {
                call.respondError(HttpStatusCode.Forbidden, "authentication_forbidden")
                return GatewayAdmissionResult(null, routeId, path)
            }
            is AuthenticationResult.Unavailable -> {
                call.respondError(HttpStatusCode.ServiceUnavailable, "authentication_unavailable")
                return GatewayAdmissionResult(null, routeId, path)
            }
        }
    }

    when (val outcome = enforceRouteRateLimits(
        policies = resolved.route.policies.rateLimits,
        clientAddress = clientAddress,
        identity = call.gatewayIdentity(),
        rateLimiters = runtime.components.rateLimiters,
    )) {
        RouteRateLimitOutcome.Allowed -> Unit
        is RouteRateLimitOutcome.Rejected -> {
            call.response.headers.append(HttpHeaders.CacheControl, "no-store")
            call.response.headers.append(HttpHeaders.RetryAfter, outcome.retryAfterSeconds.toString())
            call.respondError(HttpStatusCode.TooManyRequests, "rate_limit_exceeded")
            return GatewayAdmissionResult(null, routeId, path)
        }
        RouteRateLimitOutcome.Unavailable -> {
            call.response.headers.append(HttpHeaders.CacheControl, "no-store")
            call.respondError(HttpStatusCode.ServiceUnavailable, "rate_limit_unavailable")
            return GatewayAdmissionResult(null, routeId, path)
        }
    }

    return GatewayAdmissionResult(
        request = AdmittedGatewayRequest(path, rawQuery, origin, resolved, clientAddress),
        routeId = routeId,
        logPath = path,
    )
}

private fun ApplicationCall.expireProviderCookies(provider: AuthenticationProviderBinding) {
    provider.sessionOperations?.expireCookies().orEmpty().forEach { header ->
        response.headers.append(HttpHeaders.SetCookie, header, safeOnly = false)
    }
}

private suspend fun forward(
    call: ApplicationCall,
    resolved: ResolvedRoute,
    rawQuery: String,
    origin: TrustedRequestOrigin,
    clientAddress: String,
    runtime: GatewayRuntime,
): HttpResponse {
    val authProvider = resolved.route.policies.auth
    val disposition = runtime.components.authenticationProviders[authProvider]
        ?.credentialDisposition
        ?.takeUnless { resolved.route.policies.forwardCredential }
        ?: CredentialDisposition()
    val injectedHeaders = runtime.components.upstreamRequestHeaders[resolved.route.id].orEmpty()
    val blockedHeaders = HeaderSanitizer.requestBlockedHeaders(
        headers = call.request.headers,
        disposition = disposition,
        injectedHeaders = injectedHeaders.keys,
    ) + listOfNotNull(runtime.config.server.trustedProxyClientIpHeader?.lowercase())
    val target = resolved.targetUrl(rawQuery.takeIf { it.isNotEmpty() })
    val requestBody = if (call.request.httpMethod != HttpMethod.Get && call.request.httpMethod != HttpMethod.Head) {
        call.receiveChannel().toByteArray()
    } else {
        null
    }

    return runtime.httpClient.request(target) {
        method = call.request.httpMethod
        headers {
            appendGatewayRequestHeaders(
                call = call,
                disposition = disposition,
                injectedHeaders = injectedHeaders,
                blockedHeaders = blockedHeaders,
                origin = origin,
                clientAddress = clientAddress,
            )
        }
        timeout {
            connectTimeoutMillis = resolved.route.upstream.connectTimeoutMillis
            requestTimeoutMillis = resolved.route.upstream.requestTimeoutMillis
        }
        requestBody?.let(::setBody)
    }
}

internal fun HeadersBuilder.appendGatewayRequestHeaders(
    call: ApplicationCall,
    disposition: CredentialDisposition,
    injectedHeaders: Map<String, CharArray>,
    blockedHeaders: Set<String>,
    origin: TrustedRequestOrigin,
    clientAddress: String,
) {
    call.request.headers.forEach { name, values ->
        if (name.lowercase() !in blockedHeaders) {
            val forwardedValues = if (name.equals(HttpHeaders.Cookie, ignoreCase = true)) {
                HeaderSanitizer.stripCookies(values, disposition.stripCookies)
            } else {
                values
            }
            forwardedValues.forEach { value -> append(name, value) }
        }
    }
    append("X-Forwarded-Host", origin.authority.value)
    append("X-Forwarded-Proto", origin.scheme)
    append("X-Forwarded-For", clientAddress)
    call.callId?.let { append("X-Request-ID", it) }
    injectedHeaders.forEach { (name, value) -> append(name, value.concatToString()) }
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
    if (trustedProxyHeader == null) return request.local.remoteAddress
    val values = request.headers.getAll(trustedProxyHeader).orEmpty()
    if (values.size != 1) return null
    return normalizeIpLiteral(values.single().trim())
}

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

internal fun ApplicationCall.trustedOrigin(): TrustedRequestOrigin? =
    attributes.getOrNull(trustedOriginKey)?.origin

fun ApplicationCall.gatewayIdentity(): Identity? = attributes.getOrNull(GatewayIdentityKey)

private fun Route.installHttpProxyHandlers(
    path: String,
    runtime: GatewayRuntime,
    log: org.slf4j.Logger,
) {
    get(path) { proxy(call, runtime, log) }
    head(path) { proxy(call, runtime, log) }
    post(path) { proxy(call, runtime, log) }
    put(path) { proxy(call, runtime, log) }
    patch(path) { proxy(call, runtime, log) }
    delete(path) { proxy(call, runtime, log) }
    options(path) { proxy(call, runtime, log) }
}

internal suspend fun ApplicationCall.respondError(status: HttpStatusCode, code: String) {
    respondText(
        text = "{\"error\":\"$code\"}",
        contentType = ContentType.Application.Json,
        status = status,
    )
}

private class ProxyResponseContent(
    private val upstream: HttpResponse,
    private val body: ByteReadChannel,
    configuredResponseHeaders: Set<String>,
) : OutgoingContent.ReadChannelContent() {
    private val blockedHeaders = HeaderSanitizer.responseBlockedHeaders(upstream.headers, configuredResponseHeaders)

    override val status: HttpStatusCode = upstream.status
    override val contentType: ContentType? = HeaderSanitizer.responseContentType(upstream.headers)
    override val contentLength: Long? = HeaderSanitizer.responseContentLength(upstream.headers)
    override val headers: Headers = Headers.build {
        upstream.headers.forEach { name, values ->
            if (name.lowercase() !in blockedHeaders) {
                values.forEach { value -> append(name, value) }
            }
        }
    }

    override fun readFrom(): ByteReadChannel = body
}
