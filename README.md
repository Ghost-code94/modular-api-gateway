# Modular API Gateway

Modular API Gateway is a configurable edge policy layer for JVM services. It
turns a YAML route table plus a small plugin SPI into a gateway that can run
inside a Ktor application or as a standalone reverse proxy.

Use it to:

- make public routes explicit by host, path prefix, and HTTP method;
- reject unknown hosts, routes, methods, unsafe paths, and oversized requests;
- authenticate with built-in API keys or checksum-pinned plugins;
- load plugin-owned session, rate-limit, key-management, and data-management providers;
- protect WebSocket upgrades with the same host, route, origin, and auth model;
- expose liveness/readiness checks that include active plugin health;
- keep route/security policy in configuration instead of scattering it across
  handlers.

The gateway is domain-neutral. Developers bring their own routes, upstreams,
identity system, session authority, stores, secrets, deployment platform, and
authorization rules.

## Relationship to the session system and GhostCache API

The gateway, [session_management_system](https://github.com/Ghost-code94/session_management_system),
and [ghostcache-api](https://github.com/Ghost-code94/ghostcache-api) are separate
repositories with different responsibilities. They do not imply three running
services. GhostCache currently embeds this gateway and the separately
distributed session plugin inside its API JVM:

```text
client -> ingress -> ghostcache-api JVM
                       +-- gateway middleware -> session plugin -> Redis/Valkey
                       |     admission             SID/CSRF validation
                       +-- API handlers
                             account checks and domain authorization
                             -> generic gateway operations -> loaded plugins
                             -> PostgreSQL
```

| Owner | Provides | Boundary |
| --- | --- | --- |
| This repository | Config validation, request/route admission, plugin loading/lifecycle, generic identity and operation SPIs, Ktor embedded adapter, standalone proxy | No session-specific Redis schema or GhostCache business logic |
| Session system | Session/CSRF/cookie rules, session storage adapters, and plugins implementing authentication, session lifecycle, rate limits, application caching, and cloud DEK management | Separately published plugins depend on `gateway-spi`; gateway core does not compile against the session system |
| GhostCache API | The Ktor host, login/OAuth/account checks, domain identity mapping, business authorization, routes, and PostgreSQL application data | Calls generic plugin operations instead of constructing its own session Redis clients |

The API depends on `gateway-embedded-ktor16`, packages pinned session-plugin
JARs into its image, and selects their provider types in gateway YAML. Request
authentication produces an in-process `Identity`; the API maps that identity
and checks account status without a second session-store validation pass.
Login/logout/subject revocation use the configured plugin's `SessionOperations`
binding, sharing the session manager used for authentication.

Embedded mode means no gateway-to-API HTTP hop. The plugin still connects to
Redis/Valkey and, for DEK operations, the configured cloud backend. It does not
call the older external session-manager service in this integration. Session
authority, rate-limit counters, application caches, and wrapped-DEK caches can
use different endpoints. The API's additional mind-map cache provider comes
from `modular-api-redis-plugin`, not from the session auth provider.

GhostCache also runs an API-owned ingress-secret/host guard before embedded
admission. Its trusted edge headers identify the ingress, not the browser user;
embedded session authentication does not replace that independent boundary.

The generic gateway remains domain-neutral and its session plugin is optional.
The current GhostCache API, however, requires the embedded runtime at startup
because its session, cache, and key-management adapters use those bindings.
Standalone gateway support does not make that API's embedded dependency optional.

## Runtime Modes

The same configuration model supports two runtimes.

| Mode | Use When | What It Does |
| --- | --- | --- |
| Embedded JAR | Your service is a Ktor 3.5 JVM app | Installs as in-process admission middleware before your routes |
| Standalone JAR | Your upstream can be any HTTP service | Runs as a separate Ktor/Netty reverse proxy and forwards to `upstream.url` |

Embedded mode avoids a second network hop. Standalone mode gives you a real
gateway process that can sit in front of one or more upstream services.

## Current Capabilities

- Strict YAML configuration loading and validation.
- Exact host matching.
- Canonical path-prefix matching.
- HTTP method allowlists per route.
- Anonymous routes and protected routes.
- Built-in `api-key` auth provider.
- External auth providers through `ServiceLoader` plugins.
- SHA-256-pinned plugin artifacts with optional runtime download.
- Plugin lifecycle, startup validation, readiness, and shutdown.
- Optional plugin-owned rate-limit providers exposed to embedded hosts.
- Optional plugin-owned key-management providers exposed to embedded hosts.
- Optional plugin-owned data-management providers exposed to embedded hosts.
- WebSocket admission and standalone proxy support for configured routes.
- Defensive header stripping and request ID handling.
- Liveness and readiness endpoints.
- Ktor 3.5 embedded middleware.
- Ktor/Netty standalone reverse proxy runtime.

Authorization, session storage, cookie policy, key storage, rate-limit storage,
and product rules stay outside gateway core. The gateway supplies the routing,
validation, plugin, and admission surface; provider-specific systems own their
own semantics.

## Embedded JAR

Use embedded mode when your API already owns the Ktor server and you want
gateway policy to run before your handlers.

In embedded mode:

- the host application starts normally;
- the gateway loads YAML config and plugins during startup;
- each request is admitted or rejected before route handlers run;
- accepted requests continue into the host application's normal routes;
- generic gateway identity metadata is attached to the Ktor call;
- configured rate-limit, key-management, and data-management providers are
  available through the embedded runtime.

Embedded mode does not proxy to the host application. It is middleware inside
the same JVM process.

### Dependency

```xml
<dependency>
  <groupId>io.github.ghostcode94.gateway</groupId>
  <artifactId>gateway-embedded-ktor16</artifactId>
  <version>0.1.14</version>
</dependency>
```

The artifact name keeps `ktor16` for compatibility. The current embedded module
targets Ktor `3.5.1`.

Publish or install the artifacts to a Maven repository available to your build:
local Maven, GitHub Packages, AWS CodeArtifact, or another repository you
control.

### Ktor Install

Install the gateway before your application routes:

```kotlin
import io.github.ghostcode94.gateway.embedded.ktor16.EmbeddedGatewayRuntime
import io.github.ghostcode94.gateway.embedded.ktor16.installEmbeddedGateway
import java.nio.file.Path

fun Application.module() {
    val runtime = EmbeddedGatewayRuntime.fromConfigFile(
        Path.of(System.getenv("GATEWAY_CONFIG") ?: "/etc/my-api/gateway.yaml")
    )

    installEmbeddedGateway(runtime)

    configureRoutes()
}
```

If a reviewed plugin must share classes from the host application, pass explicit
parent-first package prefixes:

```kotlin
val runtime = EmbeddedGatewayRuntime.fromConfigFile(
    Path.of("/etc/my-api/gateway.yaml"),
    parentFirstPackagePrefixes = setOf("com.example.session.")
)
```

Keep this list narrow. The default child-first plugin loading gives better
isolation between the host and plugin dependencies.

For a dependency family that must remain entirely plugin-owned, prevent a
missing plugin class from falling back to an incompatible host version:

```kotlin
val runtime = EmbeddedGatewayRuntime.fromConfigFile(
    Path.of("/etc/my-api/gateway.yaml"),
    childOnlyPackagePrefixes = setOf("io.lettuce.", "io.netty.")
)
```

Every child-only package must be complete in the plugin artifact. Parent-first
always wins when the same class matches both policies.

### Route Metadata

Most handlers do not need to inspect gateway metadata. A handler only runs after
the request passed gateway admission.

When a route needs generic identity information:

```kotlin
import io.github.ghostcode94.gateway.embedded.ktor16.embeddedGatewayAdmitted
import io.github.ghostcode94.gateway.embedded.ktor16.embeddedGatewayIdentity

get("/api/me") {
    val admitted = call.embeddedGatewayAdmitted()
    val identity = call.embeddedGatewayIdentity()

    // Use this as edge-auth metadata. Keep domain authorization local.
}
```

### Embedded Config Example

`upstream.url` is still present because embedded and standalone modes share the
same route model. Embedded mode does not open a proxy connection to that URL.

```yaml
version: 1

service:
  name: my-api-edge
  environment: production

server:
  host: 0.0.0.0
  port: 8080
  externalScheme: https

management:
  livePath: /live
  readyPath: /ready
  hosts: [localhost, 127.0.0.1, my-api]

auth:
  providers:
    internal-client:
      type: api-key
      options:
        header: X-API-Key
        secretRef: env://INTERNAL_API_KEY
        subject: internal-client
        scopes: api:read,api:write

routes:
  - id: public-login
    match:
      hosts: [api.example.com]
      pathPrefix: /api/login
      methods: [POST]
    upstream:
      url: http://127.0.0.1:8080
    policies:
      auth: anonymous

  - id: protected-api
    match:
      hosts: [api.example.com]
      pathPrefix: /api
      methods: [GET, HEAD, POST, PUT, PATCH, DELETE]
    upstream:
      url: http://127.0.0.1:8080
    policies:
      auth: internal-client
      forwardCredential: false
```

## Standalone JAR

Use standalone mode when you want a separate gateway process in front of one or
more upstream HTTP services.

In standalone mode:

- the gateway listens on its own port;
- it matches incoming host, method, and path;
- it authenticates when configured;
- it strips or forwards credentials according to route policy;
- it proxies accepted requests to `upstream.url`;
- it supports explicitly configured WebSocket proxy routes.

Build:

```bash
./mvnw verify
```

Run with an argument:

```bash
export INTERNAL_API_KEY='replace-with-a-random-secret'
java -jar gateway-app/target/modular-api-gateway.jar \
  --config=/absolute/path/to/gateway.yaml
```

Or with an environment variable:

```bash
export GATEWAY_CONFIG=/absolute/path/to/gateway.yaml
java -jar gateway-app/target/modular-api-gateway.jar
```

Example standalone route:

```yaml
routes:
  - id: protected-api
    match:
      hosts: [api.example.com]
      pathPrefix: /api
      methods: [GET, POST]
    upstream:
      url: http://127.0.0.1:9000
      stripPrefix: false
      connectTimeoutMillis: 3000
      requestTimeoutMillis: 30000
    policies:
      auth: internal-client
      forwardCredential: false
```

Call it locally with a matching host:

```bash
curl --resolve api.example.com:8080:127.0.0.1 \
  -H 'X-API-Key: replace-with-a-random-secret' \
  http://api.example.com:8080/api/example
```

## Plugins

Plugins extend the gateway without adding provider-specific code to gateway
core. A plugin can provide:

- auth providers;
- rate-limit providers;
- key-management providers;
- data-management providers;
- health contributors;
- optional host-facing operations, such as session issue or revocation helpers.

Plugins are configured explicitly. Installing a plugin JAR does not change
traffic by itself. A route or provider section must reference that plugin's
provider type.

Plugin artifacts can be pinned by SHA-256:

```yaml
plugins:
  directory: /app/plugins
  artifacts:
    - id: external-session-auth
      file: external-session-auth-1.2.3-plugin.jar
      sha256: "replace-with-real-sha256"
      sourceUrl: https://packages.example.com/external-session-auth-1.2.3-plugin.jar
      allowedRedirectHosts: []
      basicAuth:
        username: package-reader
        passwordRef: env://PLUGIN_PACKAGE_TOKEN
```

If `sourceUrl` is omitted, deployment is responsible for placing the JAR in the
plugin directory. If `sourceUrl` is present and the file is missing, the gateway
downloads it, verifies the digest, and fails startup on mismatch. Redirects are
disabled unless every destination hostname is explicitly listed in
`allowedRedirectHosts` for that artifact. Optional `basicAuth` resolves its
password through the gateway's secret resolver and never puts the credential in
the URL or YAML. Authentication is not forwarded to a redirect. A verified
artifact that is already present is loaded without resolving the download
credential or making a network request.

### Data-Management Plugin Example

Data-management plugins expose generic byte-oriented operations to embedded
hosts without exposing their storage client or key implementation:

```yaml
plugins:
  directory: ./plugins
  artifacts:
    - id: external-data-plugin
      file: external-data-plugin-1.0.0-plugin.jar
      sha256: "replace-with-real-sha256"

dataManagement:
  providers:
    application-cache:
      type: external-data
      options:
        endpointRef: env://DATA_ENDPOINT
        namespace: application
```

An embedded host calls
`runtime.dataManagementOperations("application-cache")`. The stock standalone
gateway starts the provider and includes its health in readiness, but does not
turn storage operations into public HTTP endpoints. See the
[Redis data development example](examples/redis-data/README.md) for a concrete,
separately installed plugin flow.

### Session-Backed Auth Example

Gateway core does not define sessions, Redis keys, cookies, CSRF algorithms, or
revocation rules. A session plugin owns those details and translates request
results to the generic gateway SPI.

```yaml
auth:
  providers:
    browser-session:
      type: external-session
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
        csrfCookieDomain: example.com
        legacySessionCookieDomains: ""
        cookieSecure: "true"
        cookieSameSite: lax
        cookiePath: /

rateLimit:
  providers:
    browser-rate-limit:
      type: external-redis-rate-limit
      readinessImpact: degraded
      options:
        redisUrlRef: env-fallback://RATE_LIMIT_REDIS_URL,SESSION_REDIS_URL
        redisCommandTimeoutMillis: "1500"
        redisKeyPrefix: "gateway:"

keyManagement:
  providers:
    message-dek:
      type: external-cloud-dek
      readinessImpact: degraded
      options:
        redisUrlRef: env-fallback://DEK_CACHE_REDIS_URL,SESSION_REDIS_URL

dataManagement:
  providers:
    application-cache:
      type: external-redis-data
      readinessImpact: degraded
      options:
        redisUrlRef: env-fallback://APPLICATION_CACHE_REDIS_URL,SESSION_REDIS_URL
        redisKeyPrefix: "cache:"
```

Protected routes reference the configured provider:

```yaml
policies:
  auth: browser-session
  forwardCredential: true
  rateLimits:
    - provider: browser-rate-limit
      policyId: account-write
      subject: identity-subject
      limit: 30
      windowSeconds: 60
      onUnavailable: deny
```

Both standalone and embedded admission enforce `routes[].policies.rateLimits`
before the request reaches an upstream or application handler. Embedded
applications can still call `runtime.rateLimiter("browser-rate-limit")` for
domain-aware policies that require parsed application data.

Each provider binding resolves its own endpoint and owns its own client. The
gateway does not require session authority, rate-limit counters, wrapped-DEK
cache entries, and application cache data to share Redis/Valkey. Keep
`SESSION_REDIS_URL` authoritative and non-evicting; put the other workloads on
independently scalable, eviction-appropriate endpoints. The ordered fallback
references above preserve a single-cache staging deployment while dedicated
variables are introduced. Remove the fallback after every environment supplies
the workload-specific variable so an omission cannot silently place cache load
back on the session authority.

`readinessImpact: degraded` is appropriate only when the embedding application
has tested behavior for that provider being unavailable. Session authentication
normally stays `required`: a session-store outage must fail protected requests
closed, not turn them anonymous.

## Choosing A Mode

Choose embedded mode when:

- your service is a Ktor 3.5 JVM app;
- you want admission policy inside the same deployment unit;
- you want no additional gateway process, container, or network hop;
- plugin-provided operations should be directly callable by host code.

Choose standalone mode when:

- your upstream is not Ktor;
- you want one gateway in front of multiple services;
- you want independent gateway scaling and deployment;
- you want a network reverse proxy boundary.

## Design Advantages

- Config-first routing makes public surface area reviewable.
- Unknown routes fail closed instead of falling through to application code.
- Built-in API-key auth covers simple machine-to-machine use cases.
- Provider-specific integrations live in separately versioned plugins.
- SHA-256 pins make plugin artifacts explicit and auditable.
- Embedded mode gives Ktor services gateway admission without another hop.
- Standalone mode supports non-Ktor upstreams through HTTP proxying.
- The SPI keeps auth, health, rate-limit, key-management, and data-management
  extensions generic.
- Domain authorization remains in the domain service where product context
  exists.

## Operating Boundaries

- Embedded mode is middleware, not a proxy.
- Standalone mode is a proxy, and upstream services still need their own domain
  authorization.
- The gateway does not become a session store. Session persistence belongs to
  the configured provider.
- The gateway does not make plugin code safe. Treat plugin JARs as trusted
  process code and review their license, provenance, dependencies, and behavior.
- `forwardCredential: true` preserves the caller credential for the upstream.
  Use it only when the upstream intentionally accepts that coupling.
- Public configuration examples must not contain real secrets, private package
  URLs, or placeholder digests that look verified.

## Repository Layout

| Module | What it does |
| --- | --- |
| `gateway-spi` | Interfaces for auth plugins, identity, rate limits, key management, health, and secrets |
| `gateway-config` | YAML config model and validation |
| `gateway-core` | Route matching, plugin loading, API-key auth, secret resolution, health |
| `gateway-runtime-ktor` | Standalone Ktor reverse-proxy runtime |
| `gateway-embedded-ktor16` | Embedded Ktor 3.5 admission middleware |
| `gateway-app` | Executable standalone gateway JAR |

## More Docs

- [Embedded Ktor runtime](docs/embedded-ktor16.md)
- [Configuration reference](docs/configuration.md)
- [Plugin authoring](docs/plugin-authoring.md)
- [Session architecture](docs/session-architecture.md)
- [Security model](docs/security-model.md)
- [Architecture](docs/architecture.md)
- [Roadmap](docs/roadmap.md)

## Project Status

This is pre-release software. Treat public APIs and configuration as
stabilizing, not final. Use the docs and tests in this repo as the source of
truth before using it in production.

Contributions are welcome under the [Apache License 2.0](LICENSE). Security
issues should be reported through [SECURITY.md](SECURITY.md), not public issues.
