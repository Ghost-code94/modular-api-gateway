# Session-Backed Deployment Template

These templates configure modular gateway policy for `example-api` while the separately deployed session manager remains the sole session authority.

Two deployment shapes are supported:

- `gateway.yaml` runs the gateway as a standalone reverse proxy in front of the
  API and injects gateway-to-API service headers.
- `embedded-gateway.yaml` is loaded by `example-api` through the
  `gateway-embedded-ktor16` JAR. The API owns the listener and route handlers;
  the embedded gateway admits or rejects the request in-process and does not
  proxy or inject service headers.

The public API host is `api.example.com`; the browser application origin is `https://app.example.com`. The API remains the CORS authority and must allow that exact origin with credentials. Session cookies are scoped by the session system: the HttpOnly session ID stays host-only on `api.example.com`, while the JavaScript-readable CSRF cookie can use `Domain=example.com` so the frontend can echo it in the proof header.

The standalone template assumes Fly terminates public TLS and is the only
network path to the gateway listener. `externalScheme: https` prevents
downstream absolute URLs from being downgraded to HTTP, and
`trustedProxyClientIpHeader: Fly-Client-IP` is consumed as one strict IP literal,
removed, and rebuilt as `X-Forwarded-For`. If the actual ingress differs,
change or remove these fields; never enable a trusted client-IP header on a
listener clients can reach directly.

Before using it:

1. Publish the self-contained `dual-session-gateway-plugin` from the session-management repository.
2. Replace the all-zero SHA-256 and reserved `.test` source URL with the reviewed artifact digest and a direct HTTPS endpoint that returns the JAR without redirects.
3. For standalone mode, set `SESSION_MANAGER_CLIENT_HMAC_SECRET`,
   `EXAMPLE_EDGE_SHARED_SECRET`, and `EXAMPLE_EDGE_HOST` in the gateway
   environment. `EXAMPLE_EDGE_HOST` must match an entry accepted by the API's
   edge-host configuration.
4. For embedded mode, set `EMBEDDED_GATEWAY_ENABLED=true` and
   `EMBEDDED_GATEWAY_CONFIG` in the API environment, mount the pinned plugin JAR
   where `plugins.directory` points, and use `jwtSecretRef: env://JWT_SECRET`
   or another API-local secret reference with the same session-manager HMAC
   value.
5. Match the plugin namespace, tenant, issuer, cookie names, proof header, TLS, and authority endpoint to `example-api`. The template uses the API defaults `SESSION_NAMESPACE=example` and `SESSION_TENANT_ID=default`; set both environments explicitly if changing them.
6. Keep the session-manager service and its authoritative store deployed separately. Neither gateway core nor the API should connect directly to the session store.

The checked-in Fly example uses the same private plaintext gRPC endpoint as
`example-api`: `session-manager.flycast:80` with plugin TLS disabled. Do not
enable plugin TLS unless a real TLS listener or terminator is added at that
endpoint; public TLS termination at the gateway does not secure this separate
private hop.

The stock container creates `/app/plugins` for its non-root process. For a pre-provisioned deployment, mount that path read-only with the pinned JAR already present and omit `sourceUrl`; for runtime acquisition, provide a gateway-owned writable volume.

The protected routes use `forwardCredential: true`. This intentionally lets `example-api` validate the same cookie through its session-manager client during migration. The gateway's injected edge headers authenticate the gateway process to the API; they do not carry user identity. Keep credential forwarding enabled until a separately reviewed signed caller-identity mechanism exists or the route no longer needs caller identity.

In embedded mode, there is no gateway-to-API HTTP hop. The embedded runtime
does not resolve or inject `upstream.requestHeaders`; `example-api` consumes
the in-process admission attribute from `gateway-embedded-ktor16` instead. The
API still validates protected sessions through its own session-manager client.

## CORS preflights

Browser CORS preflights normally omit credentials. The `api-preflight` route
therefore admits `OPTIONS /api...` anonymously to the upstream API, which remains
the CORS policy authority and must reject unapproved origins, methods, and headers.
Do not add `OPTIONS` to `protected-api`: the session provider would correctly
reject the credential-free preflight with `401` before the API could answer it.
In standalone mode, the preflight route still injects the gateway-to-API service
headers, so the API does not need a direct-access exception for `OPTIONS`. In
embedded mode, the API accepts the in-process gateway admission attribute
instead.

## Logout cleanup

POST `/api/logout` and `/logout` bypass edge session authentication. This narrow
pass-through is needed because an invalid or expired cookie is rejected by the
edge plugin before `example-api` can emit its expiry cookies. In standalone
mode the route still receives gateway-to-API service headers; in embedded mode
it carries in-process admission. The gateway has no cookie lifecycle authority
and must not claim that an edge `401` clears browser state.

The API remains authoritative: a valid logout still requires its normal session
and CSRF proof, while invalid-session hydration/cleanup can expire browser
cookies. Keep these exceptions POST-only, and audit deeper paths because route
matching is prefix-based.

## Public-route audit

Gateway route matching is prefix-based. A public exception such as `/api/login` also covers deeper paths under that prefix for the listed methods. The template narrows exceptions by both prefix and HTTP method, but it cannot express an exact-path-only rule.

Audit every public exception against the current API route table before deployment and after every route change. In particular, review login/logout cleanup, account creation, OAuth callbacks, email verification, password reset, public helper/map endpoints, Stripe webhook, and health behavior. Delete exceptions that are not required. Despite its name, `/api/public-config` is currently inside the API's authenticated block and is intentionally not an anonymous gateway exception. Do not expose `/metrics` through the public gateway.

## WebSockets

The `/ws` and more-specific `/ws/maps` routes opt into WebSocket handling and
authenticate the browser session before the downstream connection is upgraded.
They allow exactly `https://app.example.com` as the browser `Origin`; a missing,
duplicate, malformed, or different origin receives `403` before the API's
WebSocket route runs. The upstream API must enforce the same origin independently.

Both routes use `forwardCredential: true`, so the session cookie reaches
`example-api` for the second validation during migration. In standalone mode,
query strings, paths, the accepted `Origin`, and non-stripped cookies are
preserved when the upstream handshake is rebuilt. Incoming forwarding,
handshake, and injected edge-header values are discarded and rebuilt. WebSocket
subprotocol negotiation is not supported by configuration version 1; clients
must not request `Sec-WebSocket-Protocol`.

The example sets `maxWebSocketConnectionMillis: 300000`, so an established
socket is closed after five minutes and a reconnect must pass the session plugin
again. This bounds the period in which handshake authorization can survive a
logout, session expiry, revocation, or role change. It does not make those events
immediately terminate an existing socket; use a shorter reviewed lease if the
reconnect cost and client behavior permit it.

The strict origin requirement intentionally excludes non-browser clients that
cannot set `Origin`. Such a client must send one exact configured origin or use a
separate, explicitly reviewed route and authentication model.

The checked-in URL, hostname, port, artifact version, and zero digest are placeholders, not production defaults.
