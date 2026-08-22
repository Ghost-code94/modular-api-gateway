# Architecture

## System boundary

Modular API Gateway owns configuration validation, accepted hosts, static route selection, reusable edge authentication, proxy sanitization, bounded request forwarding, stable errors, and health aggregation. Upstream services own business authorization and domain invariants. Authentication systems own their provider protocols and state.

The gateway deliberately has no provider-specific session, token, account, database, or cookie-policy model. Optional authentication behavior enters through the generic plugin SPI.

## Module graph

```text
gateway-spi
    ^
    |
gateway-config
    ^
    |
gateway-core
    ^
    |
gateway-runtime-ktor
    ^
    |
gateway-app

gateway-core
    ^
    |
gateway-embedded-ktor16

configured plugin JARs -> depend only on gateway-spi
```

`gateway-spi` contains Kotlin/JDK contracts only. `gateway-config` parses strict YAML and performs structural validation before plugins load, then validates provider options through discovered factories. `gateway-core` resolves routes, supplies the built-in API-key factory, verifies and loads plugin artifacts, resolves secrets, and aggregates health. `gateway-runtime-ktor` translates requests and generic auth outcomes to HTTP proxy behavior. `gateway-app` loads configured plugins before binding Netty. `gateway-embedded-ktor16` translates the same policy decisions into in-process Ktor admission attributes without opening an upstream HTTP hop.

Plugin code never becomes a compile dependency of core, runtime, or app. It is trusted process code loaded in an isolated child class loader after an explicit artifact pin succeeds.

## Plugin bootstrap

```text
parse strict YAML
  -> validate base structure and artifact metadata
  -> for each configured JAR:
       use verified cache, or bounded HTTPS download when absent
       verify SHA-256
       discover exactly one GatewayPluginProvider with ServiceLoader
       verify artifact ID, SPI version, and declared factory types
  -> merge plugin factories with built-in factories
  -> validate every provider type and its options
  -> start plugin providers
  -> create provider bindings and resolve route header secrets
  -> bind the HTTP listener
```

No configured artifacts means no plugin directory access, network acquisition, class loading, or plugin lifecycle. Installing a plugin does not protect a route. `auth.providers` creates named instances, and `routes[].policies.auth` explicitly selects one.

On any initialization failure, every supplied plugin provider is closed once, including providers not yet started. Normal shutdown closes provider binding resources and then plugin providers in reverse order. Class loaders close after runtime resources.

## Request lifecycle

```text
client request
  -> validate or generate X-Request-ID
  -> canonicalize path and validate raw query
  -> validate authority and accepted host
  -> resolve exact host + method + longest segment-aware prefix
  -> reject declared or streamed bodies over the configured limit
  -> invoke anonymous, built-in, or plugin authentication provider
       authenticated -> attach generic Identity to request context
       missing/invalid -> 401 plus optional provider challenge
       forbidden -> 403
       unavailable -> 503
  -> strip hop-by-hop, spoofable forwarding, and provider credential fields
  -> strip every client header that a route will inject
  -> rebuild X-Forwarded-* and inject resolved route secrets
  -> proxy to the static upstream with route timeouts
  -> stream the upstream response with gateway security headers authoritative
```

An explicitly enabled WebSocket route follows the same lifecycle through route
resolution, trusted-origin/client-IP extraction, and provider authentication.
It additionally requires one exact allowlisted browser `Origin`. Admission runs
in a route-scoped plugin before Ktor's protocol-upgrade handler, so rejected
requests retain HTTP `401`, `403`, or `503` semantics and no upstream WebSocket
is opened. An admitted connection gets a separately generated upstream
handshake; the runtime then relays bounded frames in both directions and
propagates close/cancellation. A global bounded connection lease closes admitted
connections and requires a newly authenticated reconnect; it limits stale
handshake authorization without adding session-specific revocation semantics.
WebSocket route configuration remains generic and contains no session or
GhostCache types.

The standalone Ktor adapter exposes `ApplicationCall.gatewayIdentity()` for embedding code. The embedded Ktor adapter exposes `ApplicationCall.embeddedGatewayAdmitted()` and `ApplicationCall.embeddedGatewayIdentity()`. The gateway does not automatically turn identity fields into upstream headers. A plain subject header would be forgeable unless the upstream connection and assertion design establish an independent trust boundary.

## Authentication binding

An `AuthenticationProviderBinding` contains only generic gateway behavior:

- an `Authenticator` returning an `Identity` or typed failure;
- an optional `WWW-Authenticate` challenge;
- exact credential header/cookie names to remove before forwarding;
- optional health contributors;
- optional `SessionOperations` for plugin-owned issue, clear, expiry, and
  subject-revocation flows;
- an optional closeable resource.

The provider implements credential parsing, remote authority calls, request-proof checks, caching, and provider-specific failure mapping. `AuthenticationResult.Forbidden(reasonCode)` permits an authenticated credential to fail a provider-owned request policy without adding that policy's vocabulary to gateway SPI.

`SessionOperations` is deliberately not a storage abstraction. It exposes
provider-owned lifecycle commands as generic request/result types so an embedded
host can avoid linking to a session project or Redis client directly.

Cookie names in `CredentialDisposition` are compared exactly; header names are case-insensitive. `forwardCredential: true` bypasses only provider-declared credential stripping. Runtime-managed and route-injected header names remain protected.

## Upstream trust headers

Each route may map safe request header names to `SecretResolver` references. Values resolve at startup and are retained in mutable buffers that are erased at shutdown. The runtime always strips the same inbound names before injecting its values, so a client cannot spoof them through the gateway.

This mechanism is a generic service credential, not identity propagation. Operators must use high-entropy secrets, a protected gateway-to-upstream network, bounded rotation procedures, and upstream constant-time verification. Managed headers such as `Host`, `X-Forwarded-*`, `X-Request-ID`, hop-by-hop fields, and framing fields cannot be configured.

## Routing and origin semantics

Host matching is exact after lowercase, trailing-dot removal, IDN normalization, and optional request-port validation. Path prefixes are canonical, literal, and segment-aware. Valid UTF-8 escapes are decoded before policy selection; encoded separators, ambiguous segments, controls, malformed escapes, and route metacharacters fail before route lookup. The raw query never selects a route and is forwarded only after syntax validation.

The stock listener is plaintext HTTP/1. It accepts one raw `Host` field and never trusts forwarded authority. The supplied Netty HTTP/2 extractor is available to custom launchers and validates raw pseudoheaders against transport state.

## Health semantics

Liveness reports process availability and does not call dependencies. Readiness aggregates module-wide and provider-specific `HealthContributor` results. Required provider failures return `503`; a provider configured with `readinessImpact: degraded` reports its failure as `DEGRADED` and remains ready. Use degraded impact only for dependencies with tested application fallbacks. With no plugin contributors, readiness does not probe upstreams.

Provider bindings are also the resource-isolation boundary. Each configured
auth, rate-limit, key-management, or data-management binding may resolve a
different endpoint and owns its client, health contributors, and shutdown. The
gateway does not assume that provider-specific Redis/Valkey workloads share a
cluster, and it does not provide replication, cache coherence, or cross-region
failover. Those remain plugin and deployment responsibilities.

## Failure contract

Gateway errors are stable JSON codes without exception details:

| Condition | Status | Code |
| --- | ---: | --- |
| Malformed target, authority, path, or query | 400 | `invalid_request_*` |
| Unrecognized host | 421 | `unrecognized_host` |
| No route | 404 | `route_not_found` |
| WebSocket upgrade selects an HTTP route | 404 | `websocket_route_not_found` |
| Plain HTTP selects a WebSocket route | 426 | `websocket_upgrade_required` |
| Missing, malformed, or unlisted WebSocket origin | 403 | `websocket_origin_forbidden` |
| Oversized body | 413 | `request_body_too_large` |
| Missing or invalid provider credential | 401 | `authentication_required` |
| Provider rejects request policy | 403 | `authentication_forbidden` |
| Provider unavailable | 503 | `authentication_unavailable` |
| Upstream connect/I/O failure | 502 | `upstream_unavailable` / `upstream_io_error` |
| Upstream timeout | 504 | `upstream_timeout` |
| Unhandled runtime failure | 500 | `internal_error` |

Provider reason codes remain internal and must be low-cardinality and free of sensitive values.

## Deployment shape

The gateway is horizontally replicable. Plugin providers may depend on external authorities, but those systems remain separate deployments. Static route, provider, artifact, or digest changes require restart; hot reload is not implemented.

When used through `gateway-embedded-ktor16`, the host application owns process
lifecycle and listener binding. The embedded runtime still loads pinned plugins
and enforces route policy, but it does not proxy, resolve upstream request
headers, or inject gateway-to-upstream service credentials. A host application
that needs a local edge guard should consume the embedded admission attribute
rather than checking request headers.

Embedded hosts may opt reviewed package prefixes into parent-first plugin
loading when a plugin must share host-provided client/runtime classes. The
default remains child-first plugin isolation, and the standalone launcher does
not require host-provided plugin dependencies.

TLS termination, authentication/network restriction of the trusted ingress, proxy-chain or CIDR evaluation, client connection limits, management-network isolation, and domain authorization remain outside the executable. The runtime can consume a fixed external scheme and one strict ingress-overwritten client-IP header after the deployment establishes that trust.

## Design records

- [ADR 0001: Gateway scope](adr/0001-gateway-scope.md)
- [ADR 0002: Explicit route access](adr/0002-explicit-route-access.md)
- [ADR 0003: Keep provider-specific state outside gateway SPI](adr/0003-session-code-provenance.md)
- [ADR 0004: Use external authentication plugins](adr/0004-read-only-session-auth.md)
