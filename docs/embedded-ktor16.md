# Embedded Ktor Runtime

`gateway-embedded-ktor16` lets a Ktor 3.5 application run the gateway policy
engine inside its own process instead of starting the standalone reverse proxy.
It is intended for applications such as `ghostcache-api` that already own the
listener and routing but still want the same configurable host, route,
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
  <version>0.1.0</version>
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
standalone gateway. It validates providers, starts only route-referenced plugin
providers, aggregates plugin readiness, and closes provider resources when the
Ktor application stops.

For each request it:

- validates authority, path, query syntax, host, method, and longest-prefix
  route selection;
- handles configured liveness and readiness paths directly;
- rejects HTTP requests that select WebSocket-only routes, and WebSocket
  upgrades that select HTTP-only routes;
- enforces exact WebSocket `Origin` allowlists before upgrade;
- enforces declared `Content-Length` against `security.maxRequestBodyBytes`;
- invokes the route's configured authentication provider;
- attaches admission, route ID, and generic identity attributes before the
  application's normal route handlers continue.

Embedded mode does not proxy. `routes[].upstream.url` remains required for
configuration compatibility, but no upstream connection is opened. Route
`upstream.requestHeaders` are not resolved or injected in embedded mode because
there is no gateway-to-upstream HTTP hop.

## Session Plugins

Session behavior remains an optional plugin concern. The gateway core and
embedded runtime do not define session records, cookie policy, issuance,
rotation, revocation, CSRF, or storage. A session plugin may run in the same JVM
as the host application, but its authority service and datastore remain owned by
the session-management system.

This means an application can use the downloadable session plugin to reject
bad browser sessions before route handling, while still validating the same
credential through its own session-manager client for defense in depth.

## Session-Backed Example

Use [examples/session-backed/embedded-gateway.yaml](../examples/session-backed/embedded-gateway.yaml)
as the starting point for running gateway policy inside an upstream API process
rather than as a separate container. The example keeps the session manager
separate and loads a pinned session plugin JAR.

An API that already packages session client classes can pass a provider-specific
`parentFirstPackagePrefixes` value so the embedded plugin reuses those classes
while the session-manager process remains external.
