# Roadmap

This file separates current behavior from intended work. It is not a release-date commitment.

## Implemented baseline

- Strict version 1 YAML with base validation before plugin loading and factory validation afterward.
- Exact host/method and segment-aware longest-prefix routing to static HTTP/HTTPS upstreams.
- Explicit anonymous or named-provider access for every route.
- Built-in API-key authentication and generic plugin authentication outcomes.
- Explicit, SHA-256-pinned plugin JARs discovered through `ServiceLoader`.
- Verified local cache or optional bounded HTTPS acquisition with explicit
  redirect-host allowlists and atomic install.
- SPI compatibility, descriptor/factory consistency, duplicate handling, lifecycle cleanup, and health aggregation.
- Provider-specific optional challenge, generic 403 policy rejection, credential header/cookie stripping, and request-local identity.
- Per-route secret-backed upstream request headers with inbound spoof stripping.
- Request IDs, path/query canonicalization, body limits, stable errors, header sanitization, and streamed responses.
- Plaintext HTTP/1 stock listener plus a raw Netty HTTP/2 origin extractor for custom launchers.
- Explicit GET-only WebSocket proxying with pre-upgrade provider authentication, exact origin allowlists, bounded connection leases/frame queues, handshake sanitization, and bidirectional close propagation.

## Before first public pre-release

- Publish `gateway-spi` and the application with signed checksums, SBOM, provenance, and dependency notices.
- Define semantic compatibility rules for `GatewaySpi.VERSION`, Kotlin/JVM ABI, config changes, and plugin release lines.
- Publish a plugin contract-test kit covering validation, lifecycle, health, credential disposition, cancellation, and failure mapping.
- Add end-to-end container tests for download, cached startup, readiness, shutdown, and plugin authority outages.
- Add configuration linting that can fetch no artifacts and bind no listener.

## Authentication and authorization

- Invoke `AuthorizationPolicy` after authentication and before proxying.
- Add explicit per-route scope policy without moving domain authorization into the gateway.
- Define signed, audience-bound, replay-aware upstream identity propagation; never trust a plain subject header.
- Add safe secret and provider rotation without full process downtime.
- Evaluate bearer/JWT support as a separately versioned built-in or plugin rather than expanding core by default.

Provider-specific stateful authentication, issuance, revocation, expiry, cookie policy, and request-proof logic belong in external systems and their optional plugins. They are not gateway roadmap items. See [External session authority integration](session-architecture.md).

## Traffic and operations

- Add richer domain-aware abuse signals while retaining typed route rate limits and explicit unavailable behavior.
- Add metrics with bounded route/provider labels and trace propagation with a trust policy.
- Add upstream concurrency limits and circuit breaking.
- Add retries only for explicitly safe, replayable requests.
- Add a separate, optionally authenticated management listener.
- Add atomic hot reload only with full validation, resource handoff, and rollback semantics.
- Evaluate streaming HTTP request support independently.

## Explicitly out of scope

- Product account, billing, media, repository, or workflow code.
- Database access and domain object mapping.
- Password verification and login/callback UI flows.
- Acting as the only domain authorization layer.
- Bundling provider-specific infrastructure or plugins in the gateway distribution.
- Direct access from gateway core to an authentication authority's persistence store.
