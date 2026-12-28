# Embedded Ktor Runtime

`gateway-embedded-ktor16` lets a Ktor 3.5 application run the gateway policy
engine inside its own process instead of starting the standalone reverse proxy.
It is intended for applications that already own the listener and routing but
still want the same configurable host, route,
authentication-plugin, WebSocket-origin, body-size, and readiness behavior.

The artifact and package keep the historical `ktor16` suffix so existing host
applications can upgrade the dependency without changing imports. The module is
compiled and tested against Ktor `3.5.1`.

## Dependency

Install the gateway artifacts to a repository available to the host
application, then depend on the embedded runtime:

```xml
<dependency>
  <groupId>io.github.ghostcode94.gateway</groupId>
  <artifactId>gateway-embedded-ktor16</artifactId>
  <version>0.1.12</version>
</dependency>
```

The module is separate from
`gateway-runtime-ktor`, which targets the standalone launcher runtime.

## Installation

```kotlin
import io.github.ghostcode94.gateway.embedded.ktor16.EmbeddedGatewayRuntime
import io.github.ghostcode94.gateway.embedded.ktor16.installEmbeddedGateway
import java.nio.file.Path

fun Application.module() {
    val runtime = EmbeddedGatewayRuntime.fromConfigFile(Path.of("/etc/example/gateway.yaml"))
    installEmbeddedGateway(runtime)

    // Install the application's normal routes after this point.
}
```

If the host application intentionally provides classes that a plugin should
reuse, pass package prefixes with `parentFirstPackagePrefixes`:

```kotlin
val runtime = EmbeddedGatewayRuntime.fromConfigFile(
    Path.of("/etc/example/gateway.yaml"),
    parentFirstPackagePrefixes = setOf("com.example.session."),
)
```

The default is empty and preserves plugin child-first isolation. Use this only
for reviewed plugin APIs that must share the host application's client/runtime
implementation.

If a plugin bundles a dependency family that must never mix with the host's
version, make that package child-only:

```kotlin
val runtime = EmbeddedGatewayRuntime.fromConfigFile(
    Path.of("/etc/example/gateway.yaml"),
    childOnlyPackagePrefixes = setOf("io.lettuce.", "io.netty."),
)
```

Child-only loading tries only the plugin JAR. A missing class therefore fails
closed instead of falling back to the host. The plugin must bundle the complete
runtime closure for every child-only package. Built-in shared packages and
explicit `parentFirstPackagePrefixes` take precedence if the lists overlap.

The middleware stores admission metadata on the call:

```kotlin
call.embeddedGatewayAdmitted()
call.embeddedGatewayIdentity()
```

Applications can use `embeddedGatewayAdmitted()` to satisfy a local
gateway-to-API guard without requiring spoofable request headers. Identity is
generic gateway identity and is not automatically trusted by domain routes.
Upstream services should still perform their own authorization and, when
needed, their own session validation.

## Behavior

Embedded mode loads the same strict YAML model and plugin artifacts as the
standalone gateway. It validates providers, starts route-referenced auth
providers plus explicitly configured rate-limit, key-management, and
data-management providers, aggregates plugin readiness, and closes provider
resources when the Ktor application stops.

Artifact `basicAuth.passwordRef` values use the embedded runtime's configured
`SecretResolver`; the default resolver reads `env://NAME` from the API process and supports ordered, migration-safe references such as `env-fallback://APPLICATION_CACHE_REDIS_URL,SESSION_REDIS_URL`.
A repository Actions secret is not automatically available to that JVM. Inject
the package token through the API deployment's secret environment when an
artifact must be downloaded. No token is needed after the verified JAR has been
staged in the plugin directory.

For each request it:

- validates authority, path, query syntax, host, method, and longest-prefix
  route selection;
- handles configured liveness and readiness paths directly;
- rejects HTTP requests that select WebSocket-only routes, and WebSocket
  upgrades that select HTTP-only routes;
- enforces exact WebSocket `Origin` allowlists before upgrade;
- enforces declared `Content-Length` against `security.maxRequestBodyBytes`;
- invokes the route's configured authentication provider;
- enforces configured route rate limits using the trusted client address or authenticated identity;
- attaches admission, route ID, and generic identity attributes before the
  application's normal route handlers continue.

Configured rate-limit providers are available to host code through
`runtime.rateLimiter(providerId)` or `runtime.rateLimiterOrNull(providerId)`.
The middleware enforces `routes[].policies.rateLimits` automatically. The host
API can still choose a policy id, key, limit, and window directly when a policy
depends on parsed application data rather than gateway request metadata.

Configured key-management providers are available through
`runtime.keyManagementOperations(providerId)`. Configured data-management
providers are available through `runtime.dataManagementOperations(providerId)`.
These calls use gateway SPI types only; the host does not need the provider's
storage or cryptography implementation on its compile classpath.

Embedded mode does not proxy. `routes[].upstream.url` remains required for
configuration compatibility, but no upstream connection is opened. Route
`upstream.requestHeaders` are not resolved or injected in embedded mode because
there is no gateway-to-upstream HTTP hop.

## Session Plugins

Session behavior remains optional and plugin-owned. Gateway core does not define
session records, Redis keys, cookie contents, CSRF algorithms, or persistence.
The SPI does allow an authentication binding to expose optional
`SessionOperations`. Embedded hosts can call those operations for login,
logout, cookie expiry, and subject revocation while still depending only on the
gateway SPI.

This means an application can use a downloadable session plugin to reject bad
browser sessions before route handling and to issue or clear sessions after its
own login/logout routes complete. The plugin owns the session-management
library and storage adapter; the host API should not talk to that adapter
directly for browser session flow.

## Session-Backed Example

Use [examples/session-backed/embedded-gateway.yaml](../examples/session-backed/embedded-gateway.yaml)
as the starting point for running gateway policy inside an upstream API process
rather than as a separate container.

Use `parentFirstPackagePrefixes` only when the host deliberately owns the
shared library version. Use `childOnlyPackagePrefixes` when the plugin owns its
dependency family and mixing it with a host version would be unsafe.
