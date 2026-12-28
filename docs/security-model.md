# Security Model

## Scope

This document describes controls present in the current executable and the responsibilities left to an operator or upstream service. It is not a certification or a claim that the gateway makes an application secure.

The gateway assumes its configuration file, process environment, deployment image, and operator are trusted. It assumes an external client can control the request method, host, path, query, headers, and body.

## Trust boundaries

```text
untrusted client
    |
    v
deployment edge (TLS, network limits, trusted proxy policy)
    |
    v
modular API gateway (route and reusable edge policy)
    |
    v
upstream service (domain authorization and business invariants)
    |
    v
data and external systems
```

The gateway and upstream should use an authenticated private network or service identity in deployments where the network is not already trusted. Per-route secret-backed request headers can provide a shared service credential, but the gateway does not establish mTLS.

## Implemented controls

### Configuration fails before bind

Unknown YAML properties and invalid route, host, upstream, plugin artifact, provider, and timeout definitions stop startup. Provider and route-header secret references must resolve before the runtime is created. Plugin provider options are validated after discovery and before any plugin starts. This reduces accidental insecure fallback.

Configuration is a trusted input. A person who can change it can select arbitrary static HTTP/HTTPS upstream hosts and can mark a route anonymous.

### Host and route allowlisting

Requests must carry exactly one valid authority and use a hostname in the union of configured route and management hosts. Missing, duplicate, malformed, or multiple-colon authorities receive `400`; other unrecognized hosts receive `421` after request-target validation. Parser/path/query errors intentionally take precedence and can therefore return `400` even when the host is also unknown. Routes match exact normalized hostname, allowed method, and a segment-aware path prefix. Request data never chooses an upstream address.

The control is not DNS pinning. Upstream DNS and network egress still need normal infrastructure protections.

### Request-target normalization

The gateway canonicalizes a request path before it selects a route or authentication policy. Valid percent-encoded UTF-8 is decoded and normalized to Unicode NFC. Ambiguous separators, percent signs, backslashes, semicolons, route-template metacharacters, controls, empty segments, and dot segments fail with `400`; syntax rejected by the HTTP parser also maps to a stable `400 invalid_request_target`. Invalid paths cannot fall through to a less-protected ancestor route. The same canonical path is forwarded, with unsafe URI characters re-encoded once.

The raw query does not select a route. Its characters and UTF-8 escapes are validated before forwarding so malformed input produces a stable `400` instead of an internal proxy failure.

### Explicit access policy

Every route must declare `policies.auth`. It must be `anonymous` or name an existing provider. There is no fallback to anonymous when a provider is absent or unavailable.

API-key authentication is built in. Additional providers can be loaded only from explicitly configured, checksum-pinned plugins. Missing and invalid credentials receive the same `401`; a provider-owned request policy may return generic `403`; dependency outages return `503`. A provider challenge is optional.

For API keys, the configured secret is hashed at startup, the supplied value is hashed for comparison, and the two fixed-length digests are compared with `MessageDigest.isEqual`.

API keys remain bearer secrets. Generate high-entropy values, inject them through the environment or a custom resolver, rotate them operationally, and do not place them in YAML or source control.

### Credential minimization

Each provider binding declares credential header and exact cookie names to remove before the upstream request. `forwardCredential: true` explicitly preserves those provider credentials. The gateway does not currently forward a signed identity assertion or other authenticated subject header. An upstream therefore must apply its own authentication unless the deployment network and route design deliberately make the gateway its trust boundary.

### Header sanitization

The request proxy removes:

- standard hop-by-hop headers, including nonstandard `Proxy-Connection`;
- every header named by an incoming `Connection` value;
- `Content-Length`, `Host`, and `Forwarded`;
- the httpoxy-sensitive `Proxy` request header;
- incoming `X-Forwarded-For`, `X-Forwarded-Host`, `X-Forwarded-Port`, and `X-Forwarded-Proto`;
- every other client-supplied `X-Forwarded-*` field;
- common alternate client-address fields: `X-Real-IP`, `X-Client-IP`, `X-Cluster-Client-IP`, `X-Envoy-External-Address`, `True-Client-IP`, `CF-Connecting-IP`, `CF-Connecting-IPv6`, `Fastly-Client-IP`, and `Fly-Client-IP`;
- common method-override and original/rewrite-URL headers;
- the incoming `X-Request-ID`, after the request-ID plugin has selected a valid or generated value;
- provider-declared credential headers and cookies by default;
- every inbound header name configured for route-specific injection.

It then writes `X-Forwarded-Host` from the validated request authority, `X-Forwarded-Proto` from the transport or explicit external-scheme assertion, `X-Forwarded-For` from the direct peer or configured single trusted-ingress value, and `X-Request-ID` from the validated/generated request ID. It also injects configured route-header secrets. Response proxying removes hop-by-hop headers and any upstream `X-Request-ID`, and lets Ktor manage content type and content length.

The gateway does not maintain a trusted-proxy CIDR list or accept a forwarding chain. It can consume one explicitly named, ingress-overwritten client-IP header under the deployment constraints above.

For WebSocket proxying, client-supplied `Sec-WebSocket-Key`,
`Sec-WebSocket-Version`, `Sec-WebSocket-Extensions`,
`Sec-WebSocket-Protocol`, and `Sec-WebSocket-Accept` fields are also removed.
The downstream and upstream connections perform independent handshakes. Version
1 does not support subprotocol or extension negotiation through the gateway.

Upstreams must disable query- or form-based method overrides such as `_method`; valid query data is forwarded unchanged and an origin that deliberately reinterprets it can diverge from the gateway's wire-method policy.

### Request IDs and errors

An incoming `X-Request-ID` is accepted only when it is 8 to 128 characters using letters, digits, `.`, `_`, `:`, or `-`. Otherwise a UUID is generated. The selected ID is returned and forwarded upstream.

Gateway-generated error bodies contain stable codes, not exception messages or stack traces. Internal logs record exception type for unhandled failures.

### Logging

The proxy completion log covers rejected and forwarded proxy decisions and contains request ID, route ID (or `unresolved`), method, canonical path (or `[invalid]`), status, and duration. It does not intentionally log query strings, request bodies, response bodies, API-key values, authorization headers, cookies, provider reason codes, or injected header values.

Paths may still contain sensitive identifiers. Operators must set retention and access policies accordingly and should avoid placing secrets in URL paths.

### Upstream behavior

Upstream URLs must be absolute HTTP or HTTPS URLs with a valid port and without embedded credentials, query, fragment, or an escaped/ambiguous base path. Connect and request timeouts are set per route. Redirects are returned to the caller rather than followed by the gateway.

## Security headers

The default response headers are:

```text
X-Content-Type-Options: nosniff
Referrer-Policy: no-referrer
X-Frame-Options: DENY
```

They are configurable and can be disabled with an empty map. A configured field overrides an upstream response field with the same case-insensitive name. Runtime-managed fields such as `Content-Type`, `Content-Length`, and hop-by-hop headers cannot be configured. Content Security Policy, HSTS, CORS, and cache policy are not configured by default.

## Trusted ingress metadata

The gateway strips inbound standard forwarding and common client-IP headers. It rebuilds `X-Forwarded-Host` from the validated request authority and derives `X-Forwarded-Proto` from the listener transport unless `server.externalScheme` makes an explicit `http` or `https` deployment assertion. A configured `server.trustedProxyClientIpHeader` must contain exactly one IP literal; the source header is stripped and the canonical value becomes the sole `X-Forwarded-For` value. Invalid or missing configured values fail a proxy request closed.

These settings do not authenticate a proxy. Restrict the listener so clients cannot bypass the asserted TLS terminator, and require the ingress to remove and overwrite its client-IP header. Do not configure `CF-Connecting-IP`, `Fly-Client-IP`, or a similar source unless that named ingress is the only connection path.

HSTS should be emitted only by a TLS-terminating boundary with a reviewed domain policy. CORS and cache behavior are application-specific and remain upstream responsibilities unless a future explicit policy module is installed.

For cookie-authenticated browser routes, a CORS preflight normally has no session
cookie. Configure a method-limited anonymous `OPTIONS` route that forwards to the
upstream CORS policy, and exclude `OPTIONS` from the otherwise protected route.
The upstream must still validate the requested origin, method, and headers; an
anonymous preflight route is not permission to perform the state-changing request.

### WebSocket origin and upgrade policy

WebSocket proxying is off unless a route sets `upstream.websocket: true`. Such a
route is WebSocket-only, may declare only GET, and must configure a nonempty
`websocketOrigins` allowlist. Admission requires exactly one syntactically valid
HTTP(S) `Origin` matching that normalized allowlist. Missing, duplicate,
malformed, and unlisted values receive `403` before the protocol upgrade and
before an upstream socket is opened.

This route policy is required because browsers can attach cookies to a
cross-origin WebSocket GET without CORS preflight or an unsafe-method CSRF proof.
The origin check is an edge control, not a replacement for the upstream's own
Origin validation. Non-browser clients that omit Origin are intentionally
rejected and must send an exact allowed value or use a separately reviewed
transport/authentication design.

After origin admission, the configured generic provider authenticates through
the same request metadata and credential policy as HTTP. Missing/invalid
credentials receive HTTP `401`, provider request-policy rejection receives HTTP
`403`, and provider outage receives HTTP `503`; all occur before Ktor returns
`101`. `forwardCredential` has the same narrow meaning on the upstream
handshake. Origin, path, raw query, and remaining cookies are preserved, while
spoofable forwarding fields and route-injected names are rebuilt.

Provider authentication is evaluated at admission, not on every frame. The
strict `maxWebSocketConnectionMillis` lease limits each established connection
to 1 second through 24 hours (five minutes by default). At expiry the gateway
closes the downstream with policy code `1008` and the upstream with `1001`; a
client must reconnect and authenticate against current provider state. This
bounds exposure after logout, session expiry, revocation, or role changes, but
does not provide immediate event-driven revocation of an existing connection.

## Management endpoints

Liveness and readiness return minimal JSON and no secret data. They are not authenticated. Their GET handlers require a host listed in `management.hosts`; readiness has no external checks by default.

Use listener, ingress, firewall, or service-network rules to restrict management endpoint access. Plugin health contributors may check provider dependencies, but readiness does not check upstream routes by default.

## Request and response resource limits

`security.maxRequestBodyBytes` rejects an oversized declared `Content-Length` and bounds chunked or lengthless bodies when they are read. Non-GET/HEAD request bodies are buffered in memory up to that limit before forwarding. GET and HEAD bodies are not forwarded. Response bodies have no gateway size cap and are streamed.

WebSocket frames are bounded independently by
`security.maxWebSocketFrameBytes` (at most 16 MiB), and each session direction
uses a bounded frame queue configured by `webSocketFrameQueueCapacity` (at most
64). Relay sends suspend under backpressure. Either peer's close or cancellation
closes the other side; an oversized frame closes with WebSocket code `1009`.
Established connection time is bounded independently by
`maxWebSocketConnectionMillis`; lease shutdown and relay drain/cancellation also
use bounded close paths.

Choose the request limit with concurrent heap use in mind. Also configure connection, header, request-rate, and response limits appropriate to the deployment at the outer proxy.

## Plugin artifacts

Plugin code is fully trusted process code. The loader requires an explicit artifact ID, filename, and lowercase SHA-256. An optional HTTPS source is used only when the file is absent. Private sources can use secret-resolver-backed HTTP Basic authentication; the password is never configured in the URL and authentication is stripped from every redirect. Redirects are disabled by default; an artifact can allow at most three HTTPS redirects to exact configured hostnames on the default TLS port. A 5-second connect timeout, one 30-second download deadline, and a 64 MiB cap are enforced, and content is verified before it is atomically hard-linked into place without replacement. A cached mismatch fails closed. A cached verified artifact requires neither the source credential nor a network request.

These controls provide allowlisting and integrity, not sandboxing or code review. Pin immutable releases, scan artifacts and their bundled dependencies, protect writable plugin directories, and prefer a read-only pre-provisioned directory where runtime acquisition is unnecessary.

## External stateful authentication

The gateway SPI has no session-store or token-store abstraction. A separately
distributed provider plugin may read cookies, validate request proofs, and call
its authority, then map the result to generic outcomes. It may also expose
optional `SessionOperations` for issue, clear, expiry, and subject-revocation
commands. Cookie policy, persistence, Redis keyspace, and authority credentials
remain outside gateway core and inside the plugin/authority project.

Do not configure a route as anonymous on the assumption that installing a plugin protects it. A route must explicitly select a configured provider. See [External session authority integration](session-architecture.md).

## Authorization and rate limiting

`AuthorizationPolicy` exists as an SPI but is not invoked. Configured API-key scopes are not enforced. Upstream services must authorize every domain operation.

`RateLimiter` exists as an SPI and plugin-provided rate-limit providers can be configured, validated, started, and exposed to embedded hosts. Both runtimes enforce configured route-level policies after authentication and before dispatch. Policies can key on the trusted client address or authenticated identity, and must declare whether provider unavailability allows or denies the request. Embedded APIs should call the generic SPI explicitly only for domain-aware policies that require parsed application data.

## Not currently provided

- TLS or mTLS termination;
- trusted-proxy CIDR evaluation or multi-hop `Forwarded`/`X-Forwarded-For` chain processing (the gateway supports only one explicitly configured, ingress-supplied client-IP header and rebuilds forwarding fields from it);
- built-in stateful authentication or request-proof policy (optional plugins may provide them);
- authorization policy execution;
- body- or domain-aware abuse detection (for example email/account/device keys);
- automatic secret rotation;
- dynamic service discovery or DNS pinning;
- web application firewall behavior;
- streamed request bodies or a response-size limit;
- WebSocket subprotocol/extension passthrough or an Origin-optional WebSocket mode;
- authenticated or separate management listener;
- audit-log storage or tamper protection.

## Deployment checklist

- Terminate TLS at a reviewed boundary and protect gateway-to-upstream traffic.
- Restrict network egress to intended upstreams and DNS resolvers.
- Restrict management paths at the network edge.
- Set hard body, header, connection, and rate limits before traffic reaches the gateway.
- Store configuration as non-secret data and inject secret values separately.
- Use high-entropy API keys and leave `forwardCredential` false unless required.
- Pin and review every plugin artifact; use an operator-owned plugin directory.
- Rotate secret-backed upstream headers and ensure the upstream strips or rejects untrusted direct traffic.
- Ensure every upstream independently enforces domain authorization.
- Review log retention because paths and client network data can be sensitive.
- Monitor `401`, `421`, `502`, `503`, and `504` rates without logging credentials.
- Pin and scan the container and dependency graph in the release process.
- Exercise timeout and upstream-failure behavior before production rollout.

Report control bypasses privately according to [SECURITY.md](../SECURITY.md).
