# Configuration Reference

## Loading and precedence

The launcher chooses the YAML path in this order:

1. A `--config=/path/to/file` argument.
2. The first non-option positional argument.
3. `GATEWAY_CONFIG`.
4. `config/gateway.yaml` relative to the working directory.

After parsing YAML, the loader applies these environment overrides:

| Environment variable | Field |
| --- | --- |
| `GATEWAY_ENVIRONMENT` | `service.environment` |
| `GATEWAY_BIND_HOST` | `server.host` |
| `GATEWAY_PORT` | `server.port`; the value must parse as an integer |

An absent `GATEWAY_PORT` leaves the YAML/default value unchanged. A present non-integer value is a configuration error; it is never silently ignored. Other configuration fields have no environment override. Secrets are references rather than interpolated YAML values.

The loader rejects unknown or duplicate YAML properties and invalid nulls, then performs aggregate semantic validation. A configuration failure occurs before the server binds and exits the launcher with code `2`.

The machine-readable schema is [config/schema/gateway.schema.json](../config/schema/gateway.schema.json). It is an editor/tooling aid, not a security boundary; the strict loader and runtime validation remain authoritative. A checked-in decision corpus covers the schema's path and method patterns against Kotlin validation.

## Complete example

```yaml
version: 1

service:
  name: example-gateway
  environment: production

plugins:
  directory: ./plugins
  artifacts: []

server:
  host: 0.0.0.0
  port: 8080
  shutdownGraceMillis: 5000
  shutdownTimeoutMillis: 15000

management:
  livePath: /live
  readyPath: /ready
  hosts: [localhost, 127.0.0.1]

security:
  maxRequestBodyBytes: 1048576
  responseHeaders:
    X-Content-Type-Options: nosniff
    Referrer-Policy: no-referrer
    X-Frame-Options: DENY

auth:
  providers:
    service-client:
      type: api-key
      options:
        header: X-API-Key
        secretRef: env://SERVICE_CLIENT_API_KEY
        subject: service-client
        scopes: catalog:read,catalog:write

rateLimit:
  providers: {}

keyManagement:
  providers: {}

routes:
  - id: catalog-api
    match:
      hosts: [api.example.test]
      pathPrefix: /catalog
      methods: [GET, POST]
    upstream:
      url: https://catalog.internal/base
      stripPrefix: true
      connectTimeoutMillis: 3000
      requestTimeoutMillis: 30000
      requestHeaders:
        X-Edge-Service-Auth: env://CATALOG_EDGE_SECRET
    policies:
      auth: service-client
      forwardCredential: false
```

A runnable container-oriented example is available at [examples/basic/gateway.yaml](../examples/basic/gateway.yaml).

## Top-level fields

| Field | Required | Default | Description |
| --- | --- | --- | --- |
| `version` | Yes | None | Must be integer `1`. |
| `service` | Yes | None | Process identity and environment label. |
| `plugins` | No | `directory: plugins`, no artifacts | Integrity-pinned plugin artifacts. |
| `server` | No | See below | Listener configuration. |
| `management` | No | See below | Health paths and additional accepted hosts. |
| `security` | No | See below | Request declaration limit and response headers. |
| `auth` | No | Empty providers | Authentication provider definitions. |
| `rateLimit` | No | Empty providers | Optional plugin-owned rate-limit provider definitions for embedded hosts. |
| `keyManagement` | No | Empty providers | Optional plugin-owned key-management provider definitions for embedded hosts. |
| `dataManagement` | No | Empty providers | Optional plugin-owned data-management provider definitions for embedded hosts. |
| `routes` | No | Empty list | Ordered source route definitions; runtime compiles by longest path prefix. |

Use an explicit `routes: []` when intentionally starting a management-only process.

## `plugins`

| Field | Required | Default | Validation and behavior |
| --- | --- | --- | --- |
| `directory` | No | `plugins` | Existing non-symlink directory, resolved relative to the YAML file unless absolute. It is accessed only when artifacts are configured. |
| `artifacts` | No | Empty | Explicit plugin allowlist. IDs and filenames must be unique. |

Each artifact has:

| Field | Required | Description |
| --- | --- | --- |
| `id` | Yes | Plugin descriptor ID. Must use the normal gateway ID syntax. |
| `file` | Yes | One `.jar` filename with no path segments. |
| `sha256` | Yes | Exactly 64 lowercase hexadecimal characters. |
| `sourceUrl` | No | Absolute HTTPS URL without credentials or fragment, used only when `file` is absent. |
| `allowedRedirectHosts` | No | Exact hostnames permitted as HTTPS redirect destinations for this artifact. Empty disables redirects. Requires `sourceUrl`. |
| `basicAuth` | No | HTTP Basic credentials for the exact `sourceUrl`. Requires `sourceUrl`, a non-secret `username`, and a secret-resolver `passwordRef`. |

An existing artifact is verified and never downloaded again. It does not require a download credential, resolve `basicAuth.passwordRef`, or make a network request. An existing digest mismatch fails startup and is not overwritten. For an absent artifact with `sourceUrl`, the stock loader uses a 5-second connect timeout and one 30-second overall download deadline, caps content at 64 MiB, verifies a temporary file, and atomically hard-links it into place without replacement. The plugin directory must therefore support same-filesystem hard links. Redirects are disabled by default. When explicitly enabled, at most three redirects are accepted; every destination must remain HTTPS, use the default TLS port, and match an exact `allowedRedirectHosts` entry. Basic authentication is sent only for the initial artifact request and is stripped from every redirected request. An absent artifact without `sourceUrl` is a startup error.

The executable resolver accepts `env://NAME` for `basicAuth.passwordRef`. Keep
the token in the standalone or embedded process environment and inject it with
the deployment's secret manager. A GitHub Actions repository secret is scoped
to workflow jobs and does not automatically become a Fly secret, ECS task
secret, container environment variable, or local JVM environment variable.

An embedding application that injects a custom `PluginArtifactFetcher` can use
an artifact redirect allowlist only when that fetcher implements
`RedirectAwarePluginArtifactFetcher`; otherwise startup fails closed rather
than silently discarding the configured policy.

Every JAR must expose exactly one `GatewayPluginProvider` through `ServiceLoader`, match the configured ID, target the current SPI version, and accurately declare its provider factory types. See [Plugin authoring](plugin-authoring.md).

## `service`

| Field | Required | Default | Validation |
| --- | --- | --- | --- |
| `name` | Yes | None | Must not be blank. |
| `environment` | No | `local` | Free-form label; may be overridden by `GATEWAY_ENVIRONMENT`. |

The service name and environment are logged at startup. They do not change routing.

## `server`

| Field | Required | Default | Validation and behavior |
| --- | --- | --- | --- |
| `host` | No | `0.0.0.0` | Nonblank bind address. |
| `port` | No | `8080` | Integer from 1 through 65535. |
| `externalScheme` | No | Transport-derived | Exact `http` or `https`. Set only when a trusted ingress terminates public TLS; the gateway uses it for rebuilt `X-Forwarded-Proto`. |
| `trustedProxyClientIpHeader` | No | Direct peer | Valid non-protocol HTTP header name. Requires exactly one strict IP literal per proxied request, removes the source header, and rebuilds `X-Forwarded-For`. |
| `shutdownGraceMillis` | No | `5000` | Must be nonnegative. Applied to the Netty shutdown grace period. |
| `shutdownTimeoutMillis` | No | `15000` | Must be positive. Applied to the Netty shutdown timeout. |

The stock application starts a plaintext HTTP/1 Netty listener and explicitly disables HTTP/2 and h2c. Configure TLS and external request limits at a load balancer, ingress, or service proxy. The gateway never trusts inbound `Forwarded` or `X-Forwarded-*` values. `externalScheme` is a fixed deployment assertion, and `trustedProxyClientIpHeader` is safe only when firewall, private-network, or ingress rules ensure every connection came from a proxy that removes and overwrites that header. A missing, duplicate, comma-separated, hostname, port-bearing, or malformed configured client-IP value fails the proxied request with `400`; management health requests do not require it.

## `management`

| Field | Required | Default | Validation and behavior |
| --- | --- | --- | --- |
| `livePath` | No | `/live` | Canonical literal absolute path, with no template syntax or trailing slash. Must differ from `readyPath`. |
| `readyPath` | No | `/ready` | Canonical literal absolute path, with no template syntax or trailing slash. Must differ from `livePath`. |
| `hosts` | No | `localhost`, `127.0.0.1` | Hostnames without scheme, port, credentials, path, or whitespace. Adds hosts to the accepted-host set. |

Only GET handlers are installed for the management paths. They require a host in `management.hosts`; a hostname used only by a proxy route receives `421` on these paths. This field does not create a separate management listener or authenticate the endpoints.

Liveness returns:

```json
{"status":"UP"}
```

Readiness returns the aggregate status and number of checks, for example:

```json
{"status":"UP","checks":0}
```

No built-in upstream checks are registered. Configured plugins may contribute readiness checks for their own dependencies.

## `security`

| Field | Required | Default | Validation and behavior |
| --- | --- | --- | --- |
| `maxRequestBodyBytes` | No | `1048576` | Positive integer. Bounds declared and chunked bodies read by the proxy. |
| `maxWebSocketFrameBytes` | No | `1048576` | Integer from 1 through 16777216. Bounds decoded frames in either WebSocket direction. |
| `webSocketFrameQueueCapacity` | No | `8` | Integer from 1 through 64. Bounds each WebSocket session's incoming and outgoing frame queues. |
| `maxWebSocketConnectionMillis` | No | `300000` | Integer from 1000 through 86400000. Maximum established WebSocket lifetime before the gateway closes it and requires a newly authenticated connection. |
| `responseHeaders` | No | `X-Content-Type-Options: nosniff`, `Referrer-Policy: no-referrer`, `X-Frame-Options: DENY` | Names must be valid and case-insensitively unique HTTP field names, values must be single-line, and runtime-managed headers are forbidden. |

Configured response headers are appended to gateway responses. On proxied responses, an upstream field with the same case-insensitive name is removed so the configured value is authoritative. Supplying an empty `responseHeaders: {}` disables the defaults.

The gateway rejects these runtime-managed response header names: `Connection`, `Content-Length`, `Content-Type`, `Keep-Alive`, `Proxy-Authenticate`, `Proxy-Authorization`, `Proxy-Connection`, `TE`, `Trailer`, `Transfer-Encoding`, `Upgrade`, and `X-Request-ID`.

For non-GET/HEAD proxy requests, the runtime buffers the body in memory up to `maxRequestBodyBytes` before sending it upstream. A declared oversized body is rejected early; a chunked or lengthless body is rejected when reading crosses the limit. Keep the value bounded for the available heap and use outer connection/header/rate limits as additional defense.

## `auth.providers`

Provider map keys and route IDs must match:

```text
^[a-z][a-z0-9._-]{1,63}$
```

This means an ID is 2 to 64 characters, starts with a lowercase letter, and then uses lowercase letters, digits, `.`, `_`, or `-`.

The provider ID `anonymous` is reserved. It is the explicit route-policy literal for public access and cannot name a provider.

The built-in provider type is `api-key`. Additional types are available only from explicitly configured plugins. Base configuration validation accepts syntactically valid provider types, then runtime validation requires exactly one discovered factory and invokes that factory's option validator before plugins start.

API-key options are strict. Plugin option names and required values are owned by the selected factory; all option values are strings.

| Option | Required | Default | Description |
| --- | --- | --- | --- |
| `header` | Yes | None | Valid, non-runtime-managed request header containing exactly one key value, matched case-insensitively. |
| `secretRef` | Yes | None | Secret reference resolved at startup. |
| `subject` | No | Provider ID | Subject placed in the internal `Identity`. |
| `scopes` | No | Empty | Comma-separated values placed in the internal `Identity`. |

The executable resolver accepts `env://NAME`, where `NAME` matches `^[A-Z_][A-Z0-9_]{0,127}$`. It also accepts `env-fallback://PRIMARY,FALLBACK` (up to four names) and returns the first populated value. Use fallback references only for staged endpoint migrations; keep the authoritative secret name last until every environment supplies the workload-specific name. Empty and missing values fail startup without binding the server.

An API-key credential may not use a hop-by-hop header or any header managed for routing and correlation: `Host`, `Proxy`, `Forwarded`, any `X-Forwarded-*` field, `X-Request-ID`, method-override fields, or original/rewrite-URL fields.

Example:

```yaml
auth:
  providers:
    partner-key:
      type: api-key
      options:
        header: X-Partner-Key
        secretRef: env://PARTNER_GATEWAY_KEY
        subject: partner-a
        scopes: orders:read
```

The scopes and subject are not forwarded and no authorization policy consumes them today. A plugin-authenticated identity is retained in Ktor request context through `gatewayIdentity()` but is likewise not forwarded automatically.

## `rateLimit.providers` and `keyManagement.providers`

These sections use the same provider shape as `auth.providers`:

```yaml
keyManagement:
  providers:
    app-dek:
      type: external-plugin-type
      options:
        optionName: optionValue
```

Provider ids and types use the normal gateway id syntax. The gateway validates
the selected plugin factory at startup and exposes configured bindings to
embedded hosts through runtime accessors. Route rate-limit policies invoke rate
limit providers during both standalone and embedded admission. Standalone proxy
routing does not invoke key-management providers directly; an embedding API
decides when to call the provider and how to handle unavailable key material.

### `policies.rateLimits`

Each route can declare zero or more rate-limit policies:

```yaml
policies:
  auth: anonymous
  rateLimits:
    - provider: browser-rate-limit
      policyId: account-create-ip
      subject: client-address
      limit: 5
      windowSeconds: 600
      onUnavailable: allow
```

`provider` must name a configured `rateLimit.providers` binding. `policyId` is
the stable counter namespace. `subject` is either `client-address`, derived only
from the gateway's trusted client-address path, or `identity-subject`, which is
valid only on authenticated routes and namespaces the subject with tenant and
issuer. Limits are evaluated in declaration order. A rejection returns `429`
with `Retry-After`; `onUnavailable: deny` returns `503`, while `allow` continues
to the next policy. The default is fail-closed (`deny`), so degraded fail-open
behavior must be chosen explicitly.

## `routes`

### `match`

| Field | Required | Default | Description |
| --- | --- | --- | --- |
| `hosts` | Yes | None | Nonempty set of exact hostnames, without scheme, credentials, path, port, or whitespace. |
| `pathPrefix` | Yes | None | Canonical literal, segment-aware absolute prefix. `/` is the only value that may end in `/`. |
| `methods` | No | `GET` | Nonempty subset of GET, HEAD, POST, PUT, PATCH, DELETE, OPTIONS. Case is normalized by runtime validation. |

Host matching is case-insensitive after normalization. Configuration does not support wildcard hosts. A request authority may contain an optional numeric port from 1 through 65535; the port is ignored during matching, so `api.example.test:8443` matches configured host `api.example.test`. Ambiguous, duplicated, missing, or malformed authorities receive `400 invalid_request_authority`. The engine-neutral Ktor default accepts a single HTTP/1 `Host` field. The stock launcher is HTTP/1-only. A custom Netty HTTP/2 launcher must use the supplied extractor, which validates raw pseudoheader cardinality, requires authority/scheme/method/path, rejects CONNECT, validates `:scheme` against connection TLS state, and rejects a conflicting ordinary `Host`. Bracketed IPv6 authorities are not supported in configuration version 1.

`/api` matches `/api` and `/api/items`; it does not match `/apiary`. If `/api/admin` and `/api` both match, `/api/admin` wins. Two routes may not declare the same normalized host, exact path prefix, and method tuple.

Configured paths cannot contain percent escapes, backslashes, semicolons, `*`, `{`, `}`, query/fragment delimiters, control characters, empty segments, or `.`/`..` segments. Incoming percent-encoded UTF-8 characters are decoded and normalized to Unicode NFC before routing, so `/%61dmin`, `/users%3Aadmin`, and `/caf%C3%A9` select the same policies as `/admin`, `/users:admin`, and `/café`. Encoded `/`, `\\`, `%`, `;`, `?`, `#`, `*`, `{`, `}`, invalid UTF-8, double slashes, and dot segments receive `400 invalid_request_path`. Syntax rejected earlier by Ktor's HTTP parser receives `400 invalid_request_target`.

### `upstream`

| Field | Required | Default | Description |
| --- | --- | --- | --- |
| `url` | Yes | None | Absolute HTTP or HTTPS URL with a host and optional port 1-65535; no credentials, query, fragment, or escaped/ambiguous base path. |
| `stripPrefix` | No | `false` | Remove the route prefix before appending the path to the upstream base. |
| `connectTimeoutMillis` | No | `3000` | Positive per-route upstream connect timeout. |
| `requestTimeoutMillis` | No | `30000` | Positive per-route total client request timeout. |
| `requestHeaders` | No | Empty | Map of safe outbound header names to secret references resolved at startup. Incoming fields with the same names are always removed before injection. |
| `websocket` | No | `false` | Explicitly changes the route into a WebSocket-only route. Its only method must be GET. |
| `websocketOrigins` | For WebSocket | None | Nonempty exact HTTP(S) origin allowlist. It is invalid on an HTTP route. |

For incoming `/api/users` and upstream `https://service.internal/base`:

| `stripPrefix` | Target path |
| --- | --- |
| `false` | `/base/api/users` |
| `true` with route prefix `/api` | `/base/users` |

Client redirects are not followed automatically. The upstream status and `Location` header are returned to the caller.

Injected header names must be valid, case-insensitively unique, and may not conflict with hop-by-hop, framing, `Host`, `Forwarded`, `X-Forwarded-*`, `X-Request-ID`, client-address, method-override, or rewrite/original-URL fields. Values are resolved through `SecretResolver`; unresolved or blank values fail startup. This is suitable for a gateway-to-upstream service credential, not a dynamic caller identity assertion.

Malformed upstream `Content-Type` and negative/invalid `Content-Length` fields are omitted rather than interpreted or copied. Ktor determines the downstream framing.

The raw query is not used for route selection. It must contain only RFC 3986 query characters and well-formed UTF-8 percent escapes. Invalid syntax receives `400 invalid_request_query`; a valid query is forwarded without semantic decoding.

For `websocket: true`, the route accepts only a valid WebSocket upgrade. A plain
HTTP GET receives `426 websocket_upgrade_required`; a WebSocket upgrade that
selects an HTTP route receives `404 websocket_route_not_found`. Path, valid raw
query, accepted `Origin`, and credentials not removed by policy are preserved in
the upstream handshake. The normal forwarding/client-IP sanitization and
secret-backed request-header injection rules apply to that handshake.

WebSocket admission requires exactly one `Origin` header whose normalized
scheme, host, and effective port match `websocketOrigins`. Only absolute `http`
or `https` origins without credentials, path, query, or fragment are valid;
default ports normalize away. Missing, duplicate, malformed, and unlisted
origins receive `403 websocket_origin_forbidden` before provider authentication,
protocol upgrade, or any upstream socket opens. This prevents cookie-authenticated
cross-site WebSocket requests. The upstream must independently validate Origin.
Non-browser clients must send an exact allowed origin; version 1 has no
allow-missing-origin switch.

Provider authentication runs before Ktor sends `101 Switching Protocols`, so
missing/invalid credentials receive an HTTP `401`, provider policy rejection an
HTTP `403`, and provider unavailability an HTTP `503`. After admission, the
upstream handshake is bounded by `requestTimeoutMillis`; an established socket
is not governed by that request deadline. Instead,
`security.maxWebSocketConnectionMillis` bounds its established lifetime. Lease
expiry closes the downstream with code `1008`, closes the upstream with `1001`,
and requires the client to reconnect through provider authentication. Both peers
use bounded frame queues and `maxWebSocketFrameBytes`, and close/cancellation is
propagated in both directions.

The lease limits how long authorization established at the handshake can remain
usable after logout, session expiry, revocation, or a role change. It does not
observe those events or provide immediate mid-connection revocation. Choose the
lease by balancing that exposure window against reconnect load and client
recovery behavior.

Version 1 does not proxy or negotiate WebSocket subprotocols or extensions.
Inbound `Sec-WebSocket-*` fields are stripped and each hop creates its own
handshake. Clients must not require `Sec-WebSocket-Protocol`.

### `policies`

| Field | Required | Default | Description |
| --- | --- | --- | --- |
| `auth` | Yes | None | Literal `anonymous` or an existing provider ID. |
| `forwardCredential` | No | `false` | Preserve credentials named by the selected provider binding instead of applying its header/cookie disposition. |

There is intentionally no default for `auth`. Public access must be written explicitly:

```yaml
policies:
  auth: anonymous
```

Provider-declared credential headers and exact cookie names are stripped before forwarding by default. Set `forwardCredential: true` only when the upstream explicitly needs the same credential and accepts the resulting trust coupling. It does not bypass the gateway's hop-by-hop, forwarding, or route-injected-header protections.

## Proxy header behavior

The gateway removes standard hop-by-hop headers (including nonstandard `Proxy-Connection`), headers named by `Connection`, WebSocket handshake fields (`Sec-WebSocket-Accept`, `Sec-WebSocket-Extensions`, `Sec-WebSocket-Key`, `Sec-WebSocket-Protocol`, and `Sec-WebSocket-Version`), `Content-Length`, `Host`, the httpoxy-sensitive `Proxy` header, `Forwarded`, all incoming `X-Forwarded-*`, common alternate client-address headers (`X-Real-IP`, `X-Client-IP`, `X-Cluster-Client-IP`, `X-Envoy-External-Address`, `True-Client-IP`, `CF-Connecting-IP`, `CF-Connecting-IPv6`, and `Fastly-Client-IP`), method-override headers, original/rewrite-URL headers, and the incoming `X-Request-ID`. It then sets `X-Forwarded-Host`, `X-Forwarded-Proto`, `X-Forwarded-For`, and the validated/generated `X-Request-ID` from its direct Ktor connection and request context. The selected request ID is authoritative; an upstream `X-Request-ID` is not copied to the client.

Disable query- or form-based method overrides such as `_method` in upstream frameworks. The gateway forwards valid query data and cannot prevent an origin from deliberately reinterpreting it as an HTTP method.

The runtime does not interpret trusted proxy chains. If another proxy sits in front, use network controls and do not assume the gateway's `X-Forwarded-For` is the original public client address.

## Startup validation summary

Startup rejects:

- unsupported configuration versions and provider types;
- blank service or bind fields and invalid numeric ranges;
- nonliteral, noncanonical, escaped, ambiguous, or trailing-slash management and route paths;
- route or management host declarations containing a scheme, port, credentials, path, or whitespace;
- malformed security or credential header names, multiline values, and runtime-managed header selections;
- provider and route IDs outside the required pattern;
- the reserved `anonymous` provider ID;
- API-key providers missing `header` or `secretRef`;
- unknown API-key options or an explicitly blank `subject`;
- duplicate route IDs or identical route match tuples;
- unsupported HTTP methods;
- invalid upstream URI schemes, hosts, ports, credentials, queries, fragments, or base paths;
- nonpositive upstream timeouts;
- route auth references to unknown providers;
- API-key secrets that cannot be resolved during runtime construction.

A present non-integer `GATEWAY_PORT` is also rejected before semantic validation.
