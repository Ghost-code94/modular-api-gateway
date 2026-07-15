# Modular API Gateway

Modular API Gateway is a domain-neutral JVM reverse proxy with explicit route access policies and small, framework-independent service provider interfaces (SPIs). It is being extracted from lessons learned in `ghostcache-api`, but it contains no GhostCache business routes, database models, tenant assumptions, or product-specific authorization.

> [!IMPORTANT]
> This repository is pre-release software. The current runtime supports exact-host routing, path-prefix HTTP and explicitly enabled WebSocket proxying, anonymous routes, API-key authentication, integrity-pinned runtime authentication plugins, strict YAML configuration, health endpoints, request IDs, and defensive header forwarding. Authorization and rate limiting remain contract-only capabilities.

## Why this repository exists

An API gateway should decide where a request goes and which reusable edge policies apply. Domain workflows belong in upstream services. This separation keeps the gateway deployable by developers whose domains, identity providers, session stores, and security requirements differ from GhostCache.

The project therefore follows four rules:

- Configuration must make route exposure explicit. There is no implicit anonymous default.
- Core contracts must not depend on Ktor, a database, or a particular cloud.
- Product-specific claims and authorization rules stay outside the gateway core.
- A feature is documented as current only when the executable invokes it.

See [Architecture](docs/architecture.md) and [ADR 0001](docs/adr/0001-gateway-scope.md) for the boundary.

## Current status

| Capability | Status |
| --- | --- |
| Exact hostname, HTTP method, and segment-aware path-prefix matching | Implemented |
| Longest matching path prefix | Implemented |
| Static HTTP/HTTPS upstreams, bounded request buffering, and streaming proxy responses | Implemented |
| Explicit GET-only WebSocket upstreams with pre-upgrade auth, exact origin allowlists, and bounded connection/frame relaying | Implemented |
| Anonymous access and environment-backed API keys | Implemented |
| Provider-specific header/cookie stripping, forwarded-header rebuilding, request IDs | Implemented |
| Pinned local or bounded HTTPS plugin acquisition and `ServiceLoader` discovery | Implemented |
| Plugin provider validation, lifecycle, health, and generic identity context | Implemented |
| Per-route secret-backed upstream request headers with inbound spoof stripping | Implemented |
| Management-host-restricted liveness and readiness endpoints | Implemented; plugins may contribute readiness checks |
| Custom `SecretResolver` and `HttpClient` injection in embedded use | Implemented |
| Ktor 3.5 embedded admission runtime for in-process API use | Implemented |
| Fixed trusted-ingress public scheme and strict single client-IP source | Implemented; requires listener network restriction |
| Authorization and rate-limit contracts | Contract only |
| Provider-specific authentication protocols | Supplied by optional plugins, not gateway core |
| TLS termination, proxy-chain/CIDR evaluation, dynamic discovery, hot reload | Not implemented |
| Stock listener protocol | Plaintext HTTP/1; HTTP/2 and h2c explicitly disabled |

The detailed delivery sequence is in the [Roadmap](docs/roadmap.md).

## Repository layout

| Module | Responsibility |
| --- | --- |
| `gateway-spi` | Framework-neutral auth, identity, provider factory, plugin lifecycle, health, rate-limit, and secret contracts |
| `gateway-config` | Strict YAML model plus structural and post-discovery provider validation |
| `gateway-core` | Route resolution, API-key provider, pinned plugin loading, environment secrets, and health aggregation |
| `gateway-runtime-ktor` | Ktor request pipeline, identity context, and reverse proxy adapter |
| `gateway-embedded-ktor16` | Ktor 3.5 admission middleware for applications that want gateway policy in-process; artifact name retained for compatibility |
| `gateway-app` | Plugin-aware Netty launcher and executable shaded JAR |

## Runtime function map

- `gateway-app` runs the standalone edge service: it accepts plaintext HTTP/1, matches exact hosts plus method/path prefixes, optionally authenticates, strips provider credentials unless configured otherwise, injects configured upstream service headers, and proxies HTTP or explicit WebSocket routes.
- `gateway-embedded-ktor16` runs the same route and authentication policy inside an existing Ktor 3.5 application. It admits or rejects requests and attaches generic gateway identity metadata, but it does not open upstream proxy connections or inject upstream headers.
- `gateway-core` owns route resolution, plugin acquisition, plugin lifecycle, API-key authentication, secret resolution, credential stripping metadata, and readiness aggregation.
- `gateway-spi` is the only contract that external authentication plugins compile against. Provider-specific credentials, session stores, remote clients, caching, proof checks, and health probes belong to the plugin and its backing service.

## Requirements

- JDK 21
- The included Maven wrapper, or Maven 3.9 or newer

## Build and test

```bash
./mvnw verify
```

The executable JAR is produced at:

```text
gateway-app/target/modular-api-gateway.jar
```

The embeddable Ktor 3.5 library JAR is produced at:

```text
gateway-embedded-ktor16/target/gateway-embedded-ktor16-0.1.1.jar
```

The binary includes `META-INF/LICENSE`, the merged project/dependency `META-INF/NOTICE`, and a generated `META-INF/THIRD-PARTY-NOTICES.txt`. The container also exposes the license and notice files under `/app`.

## Minimal configuration

Create a local YAML file outside version control:

```yaml
version: 1
service:
  name: example-gateway
  environment: local

server:
  host: 0.0.0.0
  port: 8080

management:
  livePath: /live
  readyPath: /ready
  hosts: [localhost, 127.0.0.1]

auth:
  providers:
    internal-client:
      type: api-key
      options:
        header: X-API-Key
        secretRef: env://EXAMPLE_API_KEY
        subject: local-client
        scopes: echo:read,echo:write

routes:
  - id: echo-api
    match:
      hosts: [api.localhost]
      pathPrefix: /api
      methods: [GET, POST]
    upstream:
      url: http://127.0.0.1:9000
      stripPrefix: true
      connectTimeoutMillis: 3000
      requestTimeoutMillis: 30000
    policies:
      auth: internal-client
      forwardCredential: false
```

Start the gateway:

```bash
export EXAMPLE_API_KEY='replace-with-a-random-secret'
java -jar gateway-app/target/modular-api-gateway.jar --config=/absolute/path/to/gateway.yaml
```

Then call it with a matching `Host` header:

```bash
curl --resolve api.localhost:8080:127.0.0.1 \
  -H 'X-API-Key: replace-with-a-random-secret' \
  http://api.localhost:8080/api/example
```

Configuration is validated before the server binds. Unknown YAML properties, invalid hosts, unsupported methods, unresolved secret references, and routes referencing missing auth providers stop startup. See [Configuration](docs/configuration.md) for all fields and current limitations.

## Documentation

- [Architecture](docs/architecture.md)
- [Origin extraction audit](docs/origin-extraction-audit.md)
- [Configuration reference](docs/configuration.md)
- [Embedded Ktor runtime](docs/embedded-ktor16.md)
- [Security model](docs/security-model.md)
- [Plugin and SPI authoring](docs/plugin-authoring.md)
- [External session authority integration](docs/session-architecture.md)
- [Session integration migration](docs/session-migration-from-dual-key.md)
- [Roadmap](docs/roadmap.md)
- [Architecture decision records](docs/adr/)

## External authentication boundary

The gateway has no session record, store, cookie-policy, issuance, rotation, revocation, or proof model. An external authentication system can publish a separately distributed plugin that implements the generic gateway SPI and talks to its own authoritative service. The gateway loads that plugin only when its JAR is explicitly configured and SHA-256 pinned; a route uses it only when `policies.auth` names one of its configured providers.

This keeps provider licensing and lifecycle separate from the Apache-2.0 gateway. In particular, a GPL-licensed session project and plugin are not compiled into or redistributed with the gateway. See [External session authority integration](docs/session-architecture.md), [ADR 0003](docs/adr/0003-session-code-provenance.md), and [ADR 0004](docs/adr/0004-read-only-session-auth.md).

## Public project policy

Contributions are welcome under the [Apache License 2.0](LICENSE). Review [CONTRIBUTING.md](CONTRIBUTING.md), the [Code of Conduct](CODE_OF_CONDUCT.md), and [SECURITY.md](SECURITY.md) before opening a change. Security vulnerabilities should not be filed as public issues.
