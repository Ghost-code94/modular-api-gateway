# External Session Authority Integration

## Decision

Session management remains an external authority. The gateway does not define
session records, storage, Redis keys, cookie contents, expiry rules,
request-proof algorithms, rate-limit counters, or provider clients. It exposes
a generic authentication plugin SPI plus optional plugin-owned
`SessionOperations` and `RateLimiter` bindings for embedded hosts that need
login/logout/revocation helpers or shared Redis-backed request limiting.

```text
browser/client
    |
    v
modular API gateway
    |
    +-- separately distributed authentication plugin
    |       |
    |       v
    |   session-management library/client -> authoritative store
    |
    v
upstream API
    |
    +-- optional embedded call to plugin-owned SessionOperations/RateLimiter
```

The session-management project owns the service, storage semantics, client libraries, and gateway plugin. The plugin translates the authority's result into `AuthenticationResult` and `Identity`; it does not move session ownership into the gateway.

## Repository and license boundary

The Apache-2.0 gateway does not compile against, bundle, shade, or redistribute the GPL-3.0 session-management artifacts. The session project publishes its plugin separately under its own license. An operator explicitly downloads or configures that JAR at deployment time.

Because plugin code runs in the gateway process, its license and operational trust still matter to the deployer. The SHA-256 pin proves that the configured bytes are the reviewed bytes; it does not make the plugin safe or change its license.

## Explicit opt-in

An integration requires all three steps:

1. Configure one immutable plugin artifact and its SHA-256.
2. Configure a provider whose `type` is exported by that plugin.
3. Name that provider in each protected route's `policies.auth`.

The artifact is verified and discovered when configured, and every configured provider is validated. Runtime activation happens only after step 3: without a referencing route, the plugin is not started, its provider is not created, no authority connection is opened, and its health does not affect readiness. Anonymous routes and routes using another provider are unchanged.

```yaml
plugins:
  directory: /opt/gateway/plugins
  artifacts:
    - id: dual-session-auth
      file: dual-session-gateway-plugin-0.2.8-plugin.jar
      sha256: 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
      sourceUrl: https://artifacts.example.test/session/dual-session-gateway-plugin-0.2.8-plugin.jar

auth:
  providers:
    browser-session:
      type: dual-session
      options:
        redisUrlRef: env://SESSION_REDIS_URL
        redisCommandTimeoutMillis: "1500"
        redisKeyPrefix: "sessions:"
        namespace: example
        tenantId: default
        expectedIssuer: example-api
        sessionTtlSeconds: "3600"
        csrfTtlSeconds: "3600"
        cookieName: auth_session_cookie
        csrfCookieName: csrf_token
        csrfHeaderName: X-CSRF-Token
        csrfEnabled: "true"
        sessionCookieDomain: ""
        csrfCookieDomain: example.test
        legacySessionCookieDomains: ""
        cookieSecure: "true"
        cookieSameSite: lax
        cookiePath: /

rateLimit:
  providers:
    browser-rate-limit:
      type: dual-session-redis-rate-limit
      readinessImpact: degraded
      options:
        redisUrlRef: env-fallback://RATE_LIMIT_REDIS_URL,SESSION_REDIS_URL
        redisCommandTimeoutMillis: "1500"
        redisKeyPrefix: "gateway:"

keyManagement:
  providers:
    message-dek:
      type: dual-session-aws-cloud-dek
      readinessImpact: degraded
      options:
        redisUrlRef: env-fallback://DEK_CACHE_REDIS_URL,SESSION_REDIS_URL
        redisCommandTimeoutMillis: "1500"
        redisKeyPrefix: "dek-cache:"
        dataKeyId: message-dek
        cacheTtlSeconds: "86400"
        plaintextTtlSeconds: "300"
        awsRegion: us-east-1
        awsKmsKeyId: env://AWS_MESSAGE_KMS_KEY_ID
        awsParameterName: env://AWS_MESSAGE_DEK_PARAMETER_NAME

dataManagement:
  providers:
    application-cache:
      type: dual-session-redis-data-management
      readinessImpact: degraded
      options:
        redisUrlRef: env-fallback://APPLICATION_CACHE_REDIS_URL,SESSION_REDIS_URL
        redisCommandTimeoutMillis: "1500"
        redisKeyPrefix: "cache:"
        maxKeyBytes: "512"

routes:
  - id: private-api
    match:
      hosts: [api.example.test]
      pathPrefix: /api
      methods: [GET, POST, PUT, PATCH, DELETE]
    upstream:
      url: http://api.internal:8080
      requestHeaders:
        X-Edge-Service-Auth: env://EDGE_SERVICE_AUTH
    policies:
      auth: browser-session
      forwardCredential: true
```

This example uses the current `dual-session` plugin contract. Endpoints, artifact digest, namespace, tenant, issuer, and secrets are deployment values; the plugin factory remains the authoritative option validator.

## Redis/Valkey workload isolation

Provider instances are independent runtime bindings. A separately configured
auth, rate-limit, key-management, or data-management provider resolves its own
secret reference, creates its own plugin-owned client, contributes its own
health, and closes independently. Gateway core does not pool these bindings or
route their keys through a shared Redis abstraction.

Use that boundary to separate workloads with different correctness and scaling
requirements:

| Workload | Endpoint | Required behavior |
| --- | --- | --- |
| Session records and subject revocation | `SESSION_REDIS_URL` | Authoritative, persistent, non-evicting, and fail closed |
| Rate-limit counters | `RATE_LIMIT_REDIS_URL` | Short-lived and independently scalable; the host chooses fail-open/closed behavior |
| Wrapped-DEK cache | `DEK_CACHE_REDIS_URL` | Cache-only; the owning plugin may fall back to its authoritative cloud key backend |
| Application cache | `APPLICATION_CACHE_REDIS_URL` | Evictable product data with application-owned miss behavior |

`env-fallback://PRIMARY,SESSION_REDIS_URL` is a staged migration aid supported
by the stock environment resolver. It keeps a single-cache staging/Fly runtime
working until `PRIMARY` is supplied. It does not replicate data, merge
keyspaces, fail over after startup, or make the session store a global cache.
Remove the session fallback once the dedicated endpoints are present.

Assign `readinessImpact: degraded` only to providers whose callers can safely
continue on a miss or unavailable result. Keep session authentication required.
Multiple API regions may share a workload cache only when the cache topology,
latency, eviction, and write-conflict behavior fit that workload; the gateway
does not add cross-region replication or consistency.

## Runtime mapping

The external plugin should map authority decisions as follows:

| Authority/plugin result | Gateway result |
| --- | --- |
| Valid credential and request policy | `Authenticated(Identity(...))` |
| Credential absent | `MissingCredentials` |
| Unknown, expired, revoked, corrupt, or ambiguous credential | `InvalidCredentials` |
| Valid credential but failed provider-owned request proof/policy | `Forbidden(reasonCode)` |
| Timeout or authority/storage outage | `Unavailable(reasonCode)` |

The gateway returns stable 401, 403, or 503 responses without exposing reason codes. A cookie-oriented binding normally sets `challenge = null` and lists its exact credential cookie names in `CredentialDisposition.stripCookies`.

The plugin owns remote deadlines, connection pooling, authority protocol, expiry interpretation, proof checks, rate-limit counter storage, caching, and health. It may expose health contributors so authority outages affect readiness according to the plugin's documented policy.

## Upstream migration

`forwardCredential` controls whether provider-declared credential fields survive proxying:

- `true`: keep the credential for the upstream. Use this during migration when the upstream still resolves the same session through its session client. Gateway and upstream checks are defense in depth, and the session manager remains the sole authority.
- `false`: remove the provider credential before proxying. Use this only when the upstream no longer needs that credential and another reviewed mechanism carries the required caller context.

The current gateway does not forward `Identity` dynamically. Secret-backed `upstream.requestHeaders` authenticate the gateway process to an upstream and prevent inbound spoofing, but they do not convey a user subject. Therefore an upstream that needs session identity should keep `forwardCredential: true` and validate through the session manager until a signed, audience-bound identity propagation feature exists.

Do not replace session validation with a plain client-controllable subject header. A static edge service secret establishes which gateway sent a request, not which user was authenticated.

## Responsibility matrix

| Responsibility | Gateway | External plugin | Session manager | Upstream API |
| --- | --- | --- | --- | --- |
| Route selection and HTTP proxying | Yes | No | No | No |
| Load and lifecycle generic plugin | Yes | Participates | No | No |
| Parse provider credential | No | Yes | Defines contract | Optional during migration |
| Validate credential and request proof | Maps result only | Delegates/maps | Authoritative | Via session client when required |
| Issue, rotate, revoke, logout | No | Exposes optional operations | Yes | Initiates via operations/client |
| Store session state and expiry | No | Uses authority-owned adapter | Yes | No |
| Select/cache workload endpoints | Validates generic provider config | Resolves one endpoint per binding | Defines session-store requirements | Supplies deployment values and fallback behavior |
| Domain authorization | No | No | No | Yes |
| Gateway-to-upstream service credential | Injects configured secret | No | No | Verifies |

## Availability and security

- A session authority outage must not turn a protected route anonymous.
- Plugin timeouts must be shorter than the route request timeout and propagate cancellation.
- Never log raw cookies, tokens, proof values, session payloads, subjects, or remote exception messages.
- Keep reason codes bounded and non-sensitive.
- Treat plugin health separately from liveness; liveness must not depend on the authority.
- Pin plugin versions and hashes, scan the artifact, and rotate the pin intentionally.
- Protect gateway-to-authority and gateway-to-upstream traffic with private networking and transport authentication appropriate to the deployment.
- Keep the authoritative store reachable only by the session plugin/authority
  components that own the session keyspace, not by gateway core.
- WebSocket provider checks occur at handshake. Set `maxWebSocketConnectionMillis` to bound how long a connection can outlive logout, expiry, revocation, or role changes; the lease forces a newly authenticated reconnect but is not immediate revocation.

See [Plugin authoring](plugin-authoring.md) for the exact SPI and [Session integration migration](session-migration-from-dual-key.md) for rollout sequencing.
