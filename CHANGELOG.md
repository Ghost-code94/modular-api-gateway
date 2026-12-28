# Changelog

## 0.1.14 - 2026-08-28

- Keep the verify-before-classload boundary from 0.1.13 while restoring serial artifact hashing after production-like shared-CPU measurements showed parallel hashing increased cold-start time.

## 0.1.13 - 2026-08-28

- Verify independent pinned plugin artifacts concurrently with a bounded worker pool, while completing all integrity checks before any plugin classloading or discovery.

## 0.1.12 - 2026-08-28

- Added granular startup timings for configuration loading and validation, plugin integrity/discovery, plugin activation, and every provider binding.

## 0.1.11 - 2026-08-25

- Added typed route-level rate-limit policies with trusted client-address and authenticated-identity subjects.
- Enforced the same policies in standalone and embedded Ktor admission, including explicit fail-open/fail-closed behavior and `Retry-After` responses.

## 0.1.10 - 2026-08-22

- Added per-provider readiness impact so optional cache failures can degrade health without removing a healthy application instance from service.
- Added bounded `env-fallback://PRIMARY,FALLBACK` secret references for staged workload endpoint separation.

All notable changes to this project will be documented in this file.

The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.1.0/), and the project intends to use [Semantic Versioning](https://semver.org/spec/v2.0.0.html) after its public API and release process stabilize.

## [Unreleased]

### Added

- Initial Maven multi-module structure for the SPI, configuration, core, Ktor runtime, and executable application.
- Strict version 1 YAML configuration and startup validation.
- Exact-host, HTTP-method, and segment-aware longest-prefix route resolution.
- Static HTTP/HTTPS reverse proxying with request IDs and defensive header sanitization.
- Bounded buffering for declared and chunked request bodies, with streamed upstream responses.
- Explicit anonymous or named API-key authentication on every route.
- Environment-backed secret references using the `env://NAME` scheme.
- Liveness and readiness endpoints with framework-neutral health contracts.
- Runtime integration coverage for management-host isolation, routing, authentication, request IDs, header sanitization, body limits, and upstream failures.
- Framework-neutral contracts for authentication, authorization, rate limiting, secrets, plugin provider factories, lifecycle, health, and credential disposition.
- Explicit local or bounded-HTTPS plugin artifacts with SHA-256 verification, atomic install, `ServiceLoader` discovery, and SPI compatibility checks.
- Two-stage provider validation, plugin/binding cleanup, plugin health aggregation, optional provider challenges, generic forbidden outcomes, and request-local identity.
- Selective provider header/cookie stripping and per-route secret-backed upstream request headers with inbound spoof protection.
- Route-referenced plugin activation so unused providers do not start clients or affect readiness.
- Explicit trusted-ingress public scheme and single-IP source settings for canonical downstream forwarding metadata.
- Public architecture, security, configuration, plugin authoring, provenance, and external session-authority migration documentation.
- Generated third-party license inventory and merged notices in the executable JAR and container.
- Explicit GET-only WebSocket routes with pre-upgrade provider authentication, exact origin allowlists, sanitized two-hop handshakes, bounded connection leases/frame queues, and bidirectional relay/close behavior.
- Generic data-management provider configuration, embedded operation access,
  lifecycle coverage, and a separately installed Redis plugin development example.
- Opt-in, host-allowlisted HTTPS redirects for immutable checksum-pinned plugin
  release assets.
- Secret-resolver-backed HTTP Basic authentication for private plugin artifacts,
  with credentials limited to the initial source URL and omitted from redirects.
- Opt-in child-only package prefixes for embedded plugins, preventing missing
  dependency classes from falling back to incompatible host versions.

### Security

- API-key comparison uses fixed-length SHA-256 digests and constant-time byte comparison.
- Duplicate credential headers are rejected.
- Client-provided forwarding headers and hop-by-hop headers are removed before proxying.
- Malformed and runtime-managed security or credential header names are rejected at startup.
- Configured security response headers override conflicting upstream values.
- Upstream credentials, queries, and fragments are rejected in configuration.
- Unrecognized request hosts return `421 Misdirected Request`.
- Management endpoints accept only configured management hosts.
- Configured graceful shutdown timings are applied to the Netty engine.
- Request paths are canonicalized before policy selection; ambiguous paths and malformed queries fail with stable `400` responses.
- Runtime configuration is defensively snapshotted, and secret-bearing SPI values have redacted string forms.
- Existing mismatched plugin artifacts are never overwritten; downloads are size/time bounded, reject unapproved redirects, and load only after digest verification.
- Child-only plugin packages fail closed when their artifact runtime closure is
  incomplete; built-in and explicit parent-first packages retain precedence.
- Route-injected request header names are always stripped from inbound traffic and their retained secret buffers are erased on shutdown.
- Cookie-authenticated WebSocket routes reject missing, duplicate, malformed, and unlisted origins before upgrade or upstream connection, and never forward client handshake keys, extensions, or subprotocol offers.
- Established WebSockets expire after a strict bounded lease and require an authenticated reconnect, limiting stale handshake authorization after logout, expiry, revocation, or role changes.

### Known limitations

- Authorization and rate limiting are not connected to the executable request pipeline.
- Plugin code is trusted in-process code rather than sandboxed code; artifacts require independent provenance, license, dependency, and security review.
- Request bodies other than GET and HEAD are buffered in memory up to the configured maximum before the upstream call; they are not streamed.
- Readiness has no external contributors in the stock executable and therefore does not verify upstream availability.
- WebSocket authentication is evaluated at admission and reconnect; the connection lease bounds but does not immediately revoke an established socket when provider state changes.

[Unreleased]: https://github.com/Ghost-code94/modular-api-gateway/commits/main
