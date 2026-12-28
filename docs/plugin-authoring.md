# Plugin and SPI Authoring

Plugins add authentication, rate-limit, key-management, and data-management providers without adding provider-specific code or dependencies to the gateway. Installing a plugin has no request effect by itself. `ServiceLoader` instantiates each configured artifact's plugin entrypoint for discovery and validation. A route opts in by referencing a configured provider ID for request authentication; embedded hosts can also opt into configured rate-limit, key-management, and data-management providers by provider ID. Only referenced/configured provider bindings and their clients are created or included in readiness.

## Compatibility contract

Plugins compile against `io.github.ghostcode94.gateway:gateway-spi:0.1.12` and expose one `GatewayPluginProvider` through Java `ServiceLoader`. SPI contract version `5` remains compatible with reviewed plugins compiled against gateway SPI `0.1.7`:

```text
META-INF/services/io.github.ghostcode94.gateway.spi.GatewayPluginProvider
```

The service file contains the provider implementation's fully qualified class name. A configured JAR must expose exactly one provider and should be a self-contained/shaded artifact. It must not bundle its own copy of `gateway-spi`.

The public API is:

```kotlin
object GatewaySpi {
    const val VERSION: Int = 5
}

data class PluginDescriptor(
    val id: String,
    val version: String,
    val spiVersion: Int,
    val providerTypes: Set<String>,
    val rateLimitProviderTypes: Set<String> = emptySet(),
    val keyManagementProviderTypes: Set<String> = emptySet(),
    val dataManagementProviderTypes: Set<String> = emptySet(),
)

interface GatewayPluginProvider : AutoCloseable {
    val descriptor: PluginDescriptor
    val authenticationProviderFactories: Collection<AuthenticationProviderFactory>
    val rateLimitProviderFactories: Collection<RateLimitProviderFactory>
    val keyManagementProviderFactories: Collection<KeyManagementProviderFactory>
    val dataManagementProviderFactories: Collection<DataManagementProviderFactory>
    val healthContributors: Collection<HealthContributor>
    fun start()
    override fun close()
}

interface AuthenticationProviderFactory {
    val type: String
    fun validate(options: Map<String, String>): List<String>
    fun create(context: AuthenticationProviderContext): AuthenticationProviderBinding
}

data class AuthenticationProviderContext(
    val providerId: String,
    val options: Map<String, String>,
    val secretResolver: SecretResolver,
)

data class AuthenticationProviderBinding(
    val authenticator: Authenticator,
    val challenge: String? = null,
    val credentialDisposition: CredentialDisposition = CredentialDisposition(),
    val healthContributors: Collection<HealthContributor> = emptyList(),
    val closeable: AutoCloseable? = null,
)

data class CredentialDisposition(
    val stripHeaders: Set<String> = emptySet(),
    val stripCookies: Set<String> = emptySet(),
)
```

`GatewayPluginProvider.start()` and `close()` default to no-ops. After validating the full configuration, the runtime starts only plugins that export a provider type referenced by route auth policies or by configured rate-limit, key-management, or data-management providers. It creates route-referenced auth bindings and every explicitly configured non-auth binding. An installed artifact with no referenced/configured provider stays inert until final cleanup. Normal shutdown closes binding resources in reverse creation order, then every discovered plugin provider in reverse load order. A startup failure also closes providers that were discovered but not started. Implement `close()` so it is safe after partial initialization.

The descriptor `spiVersion` must equal `GatewaySpi.VERSION`. Its `id` must match the artifact ID in gateway configuration. `providerTypes`, `rateLimitProviderTypes`, `keyManagementProviderTypes`, and `dataManagementProviderTypes` must exactly match the types exposed by their factory collections. Duplicate plugin IDs or factory types fail startup.

## Authentication outcomes

An authenticator receives only normalized, framework-neutral `RequestMetadata` and returns one of:

| Result | Gateway response |
| --- | --- |
| `Authenticated(identity)` | Continue and attach the `Identity` to request context |
| `MissingCredentials` | `401 authentication_required` |
| `InvalidCredentials` | `401 authentication_required` |
| `Forbidden(reasonCode)` | `403 authentication_forbidden` |
| `Unavailable(reasonCode)` | `503 authentication_unavailable` |

The optional binding challenge is emitted as `WWW-Authenticate` only for missing or invalid credentials. Leave it `null` for providers, such as cookie-based authenticators, that should not advertise a challenge.

Reason codes are for bounded internal classification. The gateway does not expose them in response bodies and plugin code must not include credentials, subjects, remote exception messages, or other sensitive values in them.

The Ktor adapter exposes `ApplicationCall.gatewayIdentity()` and `GatewayIdentityKey` for an embedding application. It does not synthesize identity headers or expose the identity to an upstream automatically.

## Provider validation

Configuration validation has two stages:

1. The YAML loader validates the gateway structure, artifact pins, routes, provider IDs, and provider type syntax.
2. After plugin discovery, the runtime resolves every provider type to exactly one factory and invokes `validate(options)` before any plugin starts.

Factory validation must be deterministic and side-effect free. Return safe messages such as `requires options.endpoint`; never echo option values. `create()` runs only after all provider configuration passes validation. Resolve secret references through `context.secretResolver` rather than accepting secret material directly in YAML.

ServiceLoader constructs the provider during configured artifact discovery, before the runtime knows whether a route will activate one of its types. Provider constructors, descriptor access, factory collection access, and `validate()` must not open sockets, start threads, resolve credentials, or allocate other external resources. Allocate module resources in `start()` and binding resources in `create()` so unused providers remain operationally inert.

## Credential disposition

Bindings declare which incoming credential material is removed before proxying:

```kotlin
CredentialDisposition(
    stripHeaders = setOf("Authorization"),
    stripCookies = setOf("edge_token"),
)
```

Header comparison is case-insensitive. Cookie-name comparison is exact and removes every exact-name occurrence while preserving unrelated cookies. A route with `forwardCredential: true` explicitly bypasses this provider disposition. Runtime-managed and hop-by-hop headers remain blocked regardless.

The disposition is metadata, not a credential parser. The authenticator must independently reject duplicate or ambiguous credentials.

## Health

A plugin may expose module-wide health contributors, and a binding may expose provider-specific contributors. Module health is registered when any exported provider type is active. Binding health is registered for route-referenced auth providers and explicitly configured rate-limit, key-management, or data-management providers. Contributor IDs must be unique across the active set. A provider's `readinessImpact` defaults to `required`; its `DOWN` result makes readiness return `503`. Set `readinessImpact: degraded` only when the application has a tested fallback and can safely serve traffic without that provider. Those failures are reported as `DEGRADED`, which remains ready. Exceptions become a stable failed check and are not returned to clients.

Health checks must be bounded and must not log secrets. Liveness never calls plugin dependencies.

## Artifact configuration

```yaml
plugins:
  directory: ./plugins
  artifacts:
    - id: external-auth
      file: external-auth-1.2.3.jar
      sha256: 0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
      sourceUrl: https://releases.example.test/external-auth-1.2.3.jar
      allowedRedirectHosts: []

auth:
  providers:
    browser-auth:
      type: external-cookie
      options:
        endpoint: https://auth.internal
        credentialCookie: edge_token

routes:
  - id: private-api
    match:
      hosts: [api.example.test]
      pathPrefix: /api
      methods: [GET, POST]
    upstream:
      url: http://api.internal:8080
    policies:
      auth: browser-auth
      forwardCredential: false
```

`directory` is resolved relative to the gateway YAML file unless absolute. When artifacts are configured, it must already exist and may not be a symlink. Each `file` is a single filename inside that directory. Every artifact requires a lowercase SHA-256 pin.

`sourceUrl` is optional. If the target file exists, the gateway verifies and uses it without making a network request. A digest mismatch fails startup and is never repaired by overwriting the file. If the file is absent and `sourceUrl` is present, the stock loader:

- accepts only an absolute HTTPS URL without URL credentials or a fragment;
- optionally resolves HTTP Basic `passwordRef` through the gateway's secret
  resolver and sends it only to the initial artifact URL;
- rejects redirects unless each HTTPS destination hostname is listed in the
  artifact's `allowedRedirectHosts`;
- strips artifact authentication from every redirected request;
- follows at most three allowed redirects, only to the default TLS port;
- uses a 5-second connect timeout and one 30-second overall download deadline;
- rejects declared or streamed content over 64 MiB;
- downloads to a unique temporary file in the plugin directory;
- verifies SHA-256 before atomically hard-linking the artifact into place without replacement;
- loads the JAR only after verifying the installed file again.

Without `sourceUrl`, artifact acquisition is an operator/deployment responsibility. Mount a local plugin directory read-only after provisioning when runtime download is not required. A downloadable directory must be writable during acquisition; use filesystem ownership that permits only the gateway process and avoid a shared writable volume. When a verified artifact is already present, the loader does not resolve download authentication or make a network request.

The loader does not resolve Maven coordinates, Git repositories, transitive dependencies, mutable version aliases, or registry metadata. It can authenticate an exact binary URL with secret-backed HTTP Basic credentials, but it remains a binary downloader rather than a package manager. It never clones source or executes a plugin build. Publish immutable, self-contained JARs and update the filename, URL, authentication policy, redirect allowlist, and digest together.

Embedded hosts can declare `childOnlyPackagePrefixes` for dependency families
owned by a plugin. A class in those packages must exist in the plugin JAR; the
loader will not satisfy a missing class from the host application. This avoids
split-package linkage between incompatible versions. Use
`parentFirstPackagePrefixes` only for a deliberately shared, host-owned API.
Parent-first takes precedence if the same class matches both policies.

## Minimal provider

```kotlin
class ExamplePlugin : GatewayPluginProvider {
    override val descriptor = PluginDescriptor(
        id = "external-auth",
        version = "1.2.3",
        spiVersion = GatewaySpi.VERSION,
        providerTypes = setOf("external-cookie"),
        rateLimitProviderTypes = setOf("external-rate-limit"),
        keyManagementProviderTypes = setOf("external-key-management"),
        dataManagementProviderTypes = setOf("external-data"),
    )

    override val authenticationProviderFactories = listOf(ExampleFactory())
    override val rateLimitProviderFactories = listOf(ExampleRateLimitFactory())
    override val keyManagementProviderFactories = listOf(ExampleKeyManagementFactory())
    override val dataManagementProviderFactories = listOf(ExampleDataManagementFactory())
}

class ExampleFactory : AuthenticationProviderFactory {
    override val type = "external-cookie"

    override fun validate(options: Map<String, String>): List<String> = buildList {
        if (options["credentialCookie"].isNullOrBlank()) {
            add("requires options.credentialCookie")
        }
    }

    override fun create(context: AuthenticationProviderContext): AuthenticationProviderBinding {
        val cookieName = context.options.getValue("credentialCookie")
        val authenticator = Authenticator { request ->
            // Delegate to the plugin-owned authority/client and map only to generic outcomes.
            AuthenticationResult.MissingCredentials
        }
        return AuthenticationProviderBinding(
            authenticator = authenticator,
            challenge = null,
            credentialDisposition = CredentialDisposition(stripCookies = setOf(cookieName)),
        )
    }
}
```

Rate-limit factories follow the same shape: validate string options, create the
plugin-owned backend client, and return a `RateLimitProviderBinding` with a
generic `RateLimiter`, optional health contributors, and closeables. Embedded
hosts can then call the configured limiter by provider id without linking to
the plugin's Redis/client implementation.

Plugins own provider-specific protocols, data models, proof checks, remote clients, caching, rate-limit storage, and resource cleanup. Gateway core and runtime must remain unaware of those details.

## Security rules

- Treat plugin code as fully trusted process code. A checksum establishes artifact identity, not safety.
- Pin a reviewed immutable artifact and use a controlled HTTPS origin or pre-provisioned read-only directory.
- Do not put clear secrets in plugin options, descriptor fields, errors, `toString()`, logs, metrics, or health details.
- Bound every remote call made by an authenticator or health contributor.
- Propagate coroutine cancellation.
- Fail closed on authority outages unless a separate, explicit design justifies another policy.
- Avoid global mutable state; the gateway can create multiple bindings from one factory.
- Keep domain authorization and business objects outside `Identity`. Use stable subject, tenant, issuer, scopes, and bounded claims only.
