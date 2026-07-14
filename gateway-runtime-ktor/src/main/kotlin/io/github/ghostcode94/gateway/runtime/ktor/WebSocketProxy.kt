package io.github.ghostcode94.gateway.runtime.ktor

import io.github.ghostcode94.gateway.spi.CredentialDisposition
import io.ktor.client.plugins.HttpTimeoutConfig
import io.ktor.client.plugins.timeout
import io.ktor.client.plugins.websocket.webSocketSession
import io.ktor.client.request.headers
import io.ktor.client.request.url
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.createRouteScopedPlugin
import io.ktor.server.application.install
import io.ktor.server.plugins.callid.callId
import io.ktor.server.routing.Route
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.util.AttributeKey
import io.ktor.websocket.CloseReason
import io.ktor.websocket.DefaultWebSocketSession
import io.ktor.websocket.Frame
import io.ktor.websocket.FrameTooBigException
import io.ktor.websocket.close
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.slf4j.LoggerFactory

private val webSocketAdmissionKey = AttributeKey<AdmittedGatewayRequest>("gateway-websocket-admission")

internal fun Route.installWebSocketProxyHandler(
    path: String,
    runtime: GatewayRuntime,
) {
    val log = LoggerFactory.getLogger("modular.gateway.websocket")
    val admissionPlugin = createRouteScopedPlugin("GatewayWebSocketAdmission") {
        onCall { call ->
            if (!call.isWebSocketUpgradeCandidate()) return@onCall
            val admission = admitGatewayRequest(call, runtime, GatewayTransport.WEBSOCKET)
            if (admission.request == null) {
                log.info(
                    "gateway.websocket.rejected requestId={} routeId={} path={} status={}",
                    call.callId ?: "unknown",
                    admission.routeId,
                    admission.logPath,
                    call.response.status()?.value ?: 0,
                )
                throw WebSocketAdmissionRejectedException
            }
            call.attributes.put(webSocketAdmissionKey, admission.request)
        }
    }
    val webSocketRoute = webSocket(path) {
        proxyWebSocket(
            admitted = call.attributes[webSocketAdmissionKey],
            runtime = runtime,
        )
    }
    webSocketRoute.install(admissionPlugin)
}

private fun ApplicationCall.isWebSocketUpgradeCandidate(): Boolean {
    val upgradeValues = request.headers.getAll(HttpHeaders.Upgrade).orEmpty()
    if (upgradeValues.size != 1 || !upgradeValues.single().equals("websocket", ignoreCase = true)) {
        return false
    }
    return request.headers.getAll(HttpHeaders.Connection)
        .orEmpty()
        .flatMap { value -> value.split(',') }
        .any { token -> token.trim().equals("upgrade", ignoreCase = true) }
}

internal object WebSocketAdmissionRejectedException : RuntimeException(null, null, false, false)

private suspend fun DefaultWebSocketServerSession.proxyWebSocket(
    admitted: AdmittedGatewayRequest,
    runtime: GatewayRuntime,
) {
    val log = LoggerFactory.getLogger("modular.gateway.websocket")
    val startedAt = System.nanoTime()
    val route = admitted.resolved.route
    var upstream: DefaultWebSocketSession? = null
    try {
        val authProvider = route.policies.auth
        val providerDisposition = runtime.components.authenticationProviders[authProvider]
            ?.credentialDisposition
            ?.takeUnless { route.policies.forwardCredential }
            ?: CredentialDisposition()
        val disposition = providerDisposition.copy(
            stripHeaders = providerDisposition.stripHeaders
                .filterNot { it.equals("Origin", ignoreCase = true) }
                .toSet(),
        )
        val injectedHeaders = runtime.components.upstreamRequestHeaders[route.id].orEmpty()
        val blockedHeaders = HeaderSanitizer.requestBlockedHeaders(
            headers = call.request.headers,
            disposition = disposition,
            injectedHeaders = injectedHeaders.keys,
        ) + listOfNotNull(runtime.config.server.trustedProxyClientIpHeader?.lowercase())
        val httpTarget = admitted.resolved.targetUrl(admitted.rawQuery.takeIf(String::isNotEmpty))

        upstream = withTimeout(route.upstream.requestTimeoutMillis) {
            runtime.httpClient.webSocketSession {
                url(httpTarget.toWebSocketUrl())
                headers {
                    appendGatewayRequestHeaders(
                        call = call,
                        disposition = disposition,
                        injectedHeaders = injectedHeaders,
                        blockedHeaders = blockedHeaders,
                        origin = admitted.origin,
                        clientAddress = admitted.clientAddress,
                    )
                }
                timeout {
                    connectTimeoutMillis = route.upstream.connectTimeoutMillis
                    requestTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                    socketTimeoutMillis = HttpTimeoutConfig.INFINITE_TIMEOUT_MS
                }
            }
        }

        val completion = bridgeSessions(
            downstream = this,
            upstream = upstream,
            maxConnectionMillis = runtime.config.security.maxWebSocketConnectionMillis,
        )
        if (completion == WebSocketBridgeCompletion.LEASE_EXPIRED) {
            log.info(
                "gateway.websocket.lease_expired requestId={} routeId={} leaseMs={}",
                call.callId ?: "unknown",
                route.id,
                runtime.config.security.maxWebSocketConnectionMillis,
            )
        }
    } catch (_: FrameTooBigException) {
        log.warn(
            "gateway.websocket.frame_too_big requestId={} routeId={}",
            call.callId ?: "unknown",
            route.id,
        )
        closeWithin(CloseReason(CloseReason.Codes.TOO_BIG, "frame exceeds gateway limit"))
    } catch (_: TimeoutCancellationException) {
        log.warn(
            "gateway.websocket.upstream_timeout requestId={} routeId={}",
            call.callId ?: "unknown",
            route.id,
        )
        closeWithin(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "upstream handshake timeout"))
    } catch (cause: CancellationException) {
        throw cause
    } catch (cause: Throwable) {
        log.warn(
            "gateway.websocket.upstream_failed requestId={} routeId={} type={}",
            call.callId ?: "unknown",
            route.id,
            cause::class.qualifiedName ?: "Throwable",
        )
        closeWithin(CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "upstream unavailable"))
    } finally {
        upstream?.closeWithin(CloseReason(CloseReason.Codes.GOING_AWAY, "gateway closing connection"))
        val durationMillis = (System.nanoTime() - startedAt) / 1_000_000
        log.info(
            "gateway.websocket.completed requestId={} routeId={} path={} durationMs={}",
            call.callId ?: "unknown",
            route.id,
            admitted.path,
            durationMillis,
        )
    }
}

private suspend fun bridgeSessions(
    downstream: DefaultWebSocketSession,
    upstream: DefaultWebSocketSession,
    maxConnectionMillis: Long,
): WebSocketBridgeCompletion = coroutineScope {
    val toUpstream = launch { relayFrames(downstream, upstream) }
    val toDownstream = launch { relayFrames(upstream, downstream) }
    val lease = launch { delay(maxConnectionMillis) }
    val completion = select<WebSocketBridgeCompletion> {
        toUpstream.onJoin { WebSocketBridgeCompletion.PEER_CLOSED }
        toDownstream.onJoin { WebSocketBridgeCompletion.PEER_CLOSED }
        lease.onJoin { WebSocketBridgeCompletion.LEASE_EXPIRED }
    }
    lease.cancel()
    if (completion == WebSocketBridgeCompletion.LEASE_EXPIRED) {
        toUpstream.cancel("websocket connection lease expired")
        toDownstream.cancel("websocket connection lease expired")
        withTimeoutOrNull(RELAY_CLOSE_TIMEOUT_MILLIS) {
            joinAll(toUpstream, toDownstream)
        }
        upstream.closeWithin(CloseReason(CloseReason.Codes.GOING_AWAY, "gateway connection lease expired"))
        downstream.closeWithin(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "connection lease expired"))
        return@coroutineScope completion
    }
    val drained = withTimeoutOrNull(RELAY_CLOSE_TIMEOUT_MILLIS) {
        joinAll(toUpstream, toDownstream)
        true
    } ?: false
    if (!drained) {
        toUpstream.cancel("websocket relay close timed out")
        toDownstream.cancel("websocket relay close timed out")
        joinAll(toUpstream, toDownstream)
    }
    completion
}

private suspend fun relayFrames(
    source: DefaultWebSocketSession,
    target: DefaultWebSocketSession,
) {
    var sourceClosedNormally = false
    try {
        for (frame in source.incoming) {
            target.send(frame.copy())
        }
        sourceClosedNormally = true
    } finally {
        if (sourceClosedNormally && currentCoroutineContext().isActive) {
            val reason = withTimeoutOrNull(RELAY_CLOSE_TIMEOUT_MILLIS) {
                source.closeReason.await()
            }.toRelayCloseReason()
            target.closeWithin(reason)
        }
    }
}

private suspend fun DefaultWebSocketSession.closeWithin(reason: CloseReason) {
    withTimeoutOrNull(RELAY_CLOSE_TIMEOUT_MILLIS) {
        close(reason)
    }
}

private fun CloseReason?.toRelayCloseReason(): CloseReason {
    if (this == null) return CloseReason(CloseReason.Codes.GOING_AWAY, "peer disconnected")
    return when (code.toInt()) {
        1004, 1005, 1006, 1015 -> CloseReason(CloseReason.Codes.GOING_AWAY, "peer disconnected")
        else -> this
    }
}

private fun String.toWebSocketUrl(): String = when {
    startsWith("https://") -> "wss://${removePrefix("https://")}"
    startsWith("http://") -> "ws://${removePrefix("http://")}"
    else -> error("Validated upstream target does not use HTTP(S)")
}

private const val RELAY_CLOSE_TIMEOUT_MILLIS = 1_000L

private enum class WebSocketBridgeCompletion {
    PEER_CLOSED,
    LEASE_EXPIRED,
}
