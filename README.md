# Modular API Gateway

This project is a reusable API gateway for JVM services.

The simple idea:

- You describe your public routes in YAML.
- You decide which routes are anonymous and which routes need auth.
- Auth can come from built-in API keys or from a downloadable plugin.
- Your actual API keeps its own business logic, database logic, and domain security.

The gateway can be used in two ways:

1. Embedded JAR inside your API process.
2. Standalone JAR running as its own reverse proxy.

Embedded mode is the main path proven in `ghostcache-api`. It lets the API use
gateway policy without running a separate gateway machine or container.

## What This Is

This repo is not a GhostCache-specific API. It has no GhostCache routes,
database models, tenants, or product rules.

It is a general gateway shell that can be configured by another developer for
their own domain.

It currently supports:

- exact host matching;
- path-prefix and HTTP method matching;
- anonymous routes;
- API-key auth;
- downloadable auth plugins pinned by SHA-256;
- session-auth plugins when the developer provides one;
- WebSocket admission and proxying where enabled;
- plugin-provided rate-limit providers that embedded hosts can call through
  the gateway SPI;
- request IDs and defensive header handling;
- liveness and readiness endpoints;
- embedded Ktor 3.5 admission middleware;
- standalone Ktor/Netty reverse proxy mode.

Authorization and automatic per-route rate limiting are still contract-level
extension points. The gateway defines where those belong, validates configured
plugin providers, and exposes provider-backed `RateLimiter` instances to
embedded hosts, but it does not yet ship a full stock authorization engine or
automatic route-level rate-limit policy runner.

## Use It As An Embedded JAR

Use embedded mode when your API already owns the HTTP server and you want the
gateway to run inside that same JVM.

In this mode:

- your API starts normally;
- the gateway loads its YAML config and plugins during API startup;
- every request is checked before your normal route handlers run;
- invalid hosts, unknown routes, bad methods, bad WebSocket origins, too-large
  bodies, and failed auth are rejected before domain code;
- valid requests continue into your API routes;
- the gateway attaches generic identity metadata to the Ktor call.

Embedded mode does not proxy to an upstream service. There is no second network
hop. It is admission middleware inside the API process.

### Add The Dependency

```xml
<dependency>
  <groupId>io.github.ghostcode94.gateway</groupId>
  <artifactId>gateway-embedded-ktor16</artifactId>
  <version>0.1.3</version>
</dependency>
```

The artifact name still says `ktor16` for compatibility, but the current module
is built and tested against Ktor `3.5.1`.

Your API must be able to resolve this artifact from somewhere: local Maven
(`./mvnw install`), GitHub Packages, AWS CodeArtifact, or another Maven
repository you control.

### Install It In Ktor

Install the gateway before your normal routes:

```kotlin
import io.github.ghostcode94.gateway.embedded.ktor16.EmbeddedGatewayRuntime
import io.github.ghostcode94.gateway.embedded.ktor16.installEmbeddedGateway
import java.nio.file.Path

fun Application.module() {
    val runtime = EmbeddedGatewayRuntime.fromConfigFile(
        Path.of(System.getenv("GATEWAY_CONFIG") ?: "/etc/my-api/gateway.yaml")
    )

    installEmbeddedGateway(runtime)

    // Your normal routes go after the gateway install.
    configureRoutes()
}
```

If a plugin must reuse classes that already exist in your API, pass reviewed
package prefixes:

```kotlin
val runtime = EmbeddedGatewayRuntime.fromConfigFile(
    Path.of("/etc/my-api/gateway.yaml"),
    parentFirstPackagePrefixes = setOf("com.example.session.")
)
```

Do this only for plugin APIs you control. The default keeps plugins isolated.

### Read Gateway Metadata In A Route

Most routes do not need to read this directly. The request already passed or
failed before your handler runs.

When needed:

```kotlin
import io.github.ghostcode94.gateway.embedded.ktor16.embeddedGatewayAdmitted
import io.github.ghostcode94.gateway.embedded.ktor16.embeddedGatewayIdentity

get("/api/me") {
    val admitted = call.embeddedGatewayAdmitted()
    val identity = call.embeddedGatewayIdentity()

    // Use identity as edge-auth metadata only.
    // Keep domain authorization in your API.
}
```

### Embedded Config Example

`upstream.url` is still required because the same config model is shared with
standalone mode. In embedded mode it is not used to open a proxy connection.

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

### Embedded Session Plugin Setup

The gateway core does not store sessions or know any Redis schema. If you want
browser session auth, provide a session plugin and configure it as an auth
provider. A plugin may also expose optional `SessionOperations` so the host API
can ask the same plugin to issue, clear, expire, or subject-revoke sessions
without linking to that plugin's storage implementation.

Example shape:

```yaml
plugins:
  directory: /app/plugins
  artifacts:
    - id: dual-session-auth
      file: dual-session-gateway-plugin-0.2.3-plugin.jar
      sha256: "replace-with-real-sha256"
      sourceUrl: https://packages.example.com/dual-session-gateway-plugin-0.2.3-plugin.jar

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
        csrfCookieDomain: example.com
        legacySessionCookieDomains: ""
        cookieSecure: "true"
        cookieSameSite: lax
        cookiePath: /

rateLimit:
  providers:
    browser-rate-limit:
      type: dual-session-redis-rate-limit
      options:
        redisUrlRef: env://SESSION_REDIS_URL
        redisCommandTimeoutMillis: "1500"
        redisKeyPrefix: "gateway:"
```

Embedded APIs can retrieve that configured provider with
`runtime.rateLimiter("browser-rate-limit")` and make policy decisions in their
own route code. Standalone mode starts and reports health for the configured
provider, but automatic route-level rate-limit enforcement is not implemented
yet.

Then protected routes use:

```yaml
policies:
  auth: browser-session
  forwardCredential: true
```

This is how the model stays modular:

- the gateway loads the plugin;
- the plugin validates protected requests;
- the plugin-owned session operations handle login/logout/revocation if exposed;
- the session-management project remains the source of truth for session
  storage and cookie policy;
- the API uses the gateway SPI, not Redis or plugin internals.

## Run It Standalone

Use standalone mode when you want a separate gateway process in front of one or
more upstream APIs.

In this mode:

- the gateway listens on its own port;
- it matches the incoming host, method, and path;
- it authenticates when configured;
- it strips or forwards credentials based on route policy;
- it proxies the request to `upstream.url`;
- it can proxy explicitly enabled WebSocket routes.

Build it:

```bash
./mvnw verify
```

Run it:

```bash
export INTERNAL_API_KEY='replace-with-a-random-secret'
java -jar gateway-app/target/modular-api-gateway.jar \
  --config=/absolute/path/to/gateway.yaml
```

You can also set:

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

## Which Mode Should You Choose?

Use embedded mode when:

- your API is a Ktor 3.5 JVM app;
- you do not want another gateway container or machine;
- you want route/auth policy before API handlers run;
- you want the same deployment unit as the API;
- you accept that this mode is admission middleware, not a proxy.

Use standalone mode when:

- your upstream API is not Ktor;
- you want one gateway in front of multiple services;
- you want the gateway to be a real network reverse proxy;
- you want to scale or deploy the gateway separately from the API.

## Advantages

- Public and domain-neutral: developers bring their own domain, routes, auth,
  session system, and security rules.
- Proven embedded path: the embedded gateway has been integrated into
  `ghostcache-api` and works as an API-local policy layer.
- No forced session coupling: sessions are plugin-owned, not gateway-owned.
- Safer plugin loading: plugin artifacts can be downloaded and pinned by
  SHA-256.
- Explicit routes: unknown routes do not become public by accident.
- One config model: the same route/auth config shape works for embedded and
  standalone use.
- Extensible SPI: auth providers and health checks can be added without putting
  product-specific code in the gateway core.

## Wrong Assumptions To Avoid

- "Embedded JAR" does not mean a separate gateway process. It means a library
  running inside your API process.
- Embedded mode does not proxy to your API. Your API is already handling the
  request.
- The embedded gateway JAR is not a session store by itself. If a plugin uses
  Redis, Redis remains the authoritative store and the plugin owns that adapter.
- The gateway does not remove domain authorization. Your API still decides
  whether an authenticated user can perform a product action.
- "Works with any API" is true for standalone mode today. Embedded mode is
  currently Ktor 3.5-specific. Other frameworks need their own adapter or should
  sit behind the standalone gateway.
- `forwardCredential: true` is not automatically safer. Use it only when the
  upstream API intentionally needs the original credential.
- A public repo is safe only if configs stay example-only. Do not commit real
  secrets, real plugin SHA placeholders pretending to be verified digests, or
  private package URLs that should not be public.

## Repository Layout

| Module | What it does |
| --- | --- |
| `gateway-spi` | Interfaces for auth plugins, identity, health checks, and secrets |
| `gateway-config` | YAML config model and validation |
| `gateway-core` | Route matching, plugin loading, API-key auth, secrets, health |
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

This is pre-release software. Treat public APIs and configuration as stabilizing,
not final. Use the docs and tests in this repo as the source of truth before
using it in another production API.

Contributions are welcome under the [Apache License 2.0](LICENSE). Security
issues should be reported through [SECURITY.md](SECURITY.md), not public issues.
