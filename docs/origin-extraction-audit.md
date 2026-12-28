# Origin Extraction Audit

## Purpose

This document records the July 14, 2026 architectural review of `ghostcache-api` that led to this repository. It is an extraction guide, not a compatibility promise. The reviewed application remains a useful GhostCache backend, but its full surface is not a reusable API gateway.

No implementation source from `ghostcache-api` or `session_management_system` was copied into this repository. The new code was independently authored against the boundaries below.

## What the review found

The reviewed `ghostcache-api/src` tree contained about 28,000 lines of Kotlin. Its process combined several different ownership domains:

- HTTP listener and routing;
- application authentication and session hydration;
- account, repository, cache, media, billing, and administrative workflows;
- relational persistence and migrations;
- provider-specific clients and callbacks;
- deployment, telemetry, and operational integration.

That shape is a backend-for-frontend or application monolith. It can sit at an edge, but calling the whole program an API gateway makes every product dependency part of the gateway's installation and security model.

The extraction target is deliberately smaller: accept a request, select an explicitly configured route, run reusable edge policy, forward to an upstream, and report bounded operational state.

## Retain, replace, or leave upstream

| Origin concern | Decision | New boundary |
| --- | --- | --- |
| HTTP listener | Replace | `gateway-runtime-ktor` adapter behind core/config contracts |
| Host, method, and path routing | Retain as a concept | Static, exact-host `RouteTable` with deterministic longest-prefix matching |
| Reverse proxying | Retain as a concept | Sanitized HTTP transport with bounded request bodies and per-route timeouts |
| API credentials | Replace | Framework-neutral `Authenticator`; API key is only the first implementation |
| Secret lookup | Replace | `SecretResolver`; environment lookup is the stock implementation |
| Security response headers | Retain as configuration | Validated fixed response fields, authoritative over upstream conflicts |
| Request correlation | Retain as generic edge behavior | Validated/generated request ID without product claims or credentials |
| Health | Replace | `HealthContributor` aggregation; no database-specific health in core |
| Authorization | Define a narrow contract | Future coarse edge policy; upstream keeps domain authorization |
| Rate limiting | Define a narrow contract | Future typed policy with explicit unavailable behavior |
| Session lookup | External plugin | Separately distributed authenticator delegates to its authoritative implementation; no session storage contract in gateway |
| Account and organization routes | Leave upstream | Product service |
| Cache/repository/media workflows | Leave upstream | Product services |
| Billing and payment callbacks | Leave upstream | Billing service with provider-specific verification |
| OAuth login/callback flows | Leave upstream | Authentication service or BFF |
| Session issuance, rotation, and logout | Leave upstream/plugin-owned | Embedded hosts may call optional plugin-owned `SessionOperations`; gateway core still owns no session store |
| CSRF issuance | Leave with browser session owner | A provider plugin may map failed proof to generic forbidden; gateway core has no proof model |
| Database access and migrations | Remove | Gateway core is stateless and has no database dependency |
| Cloud SDKs and deployment resources | Remove | Deployment repository or operator configuration |
| Product metrics and event payloads | Leave upstream | Gateway telemetry must use bounded generic labels |

## Coupling patterns not carried forward

### Application-level route installers

Several origin route helpers were application extensions that opened a new root `routing` block. Calling one of those helpers from inside an `authenticate` block did not guarantee that the installed route remained a child of that authentication route. Manual checks sometimes hid the topology problem.

The new Ktor runtime installs proxy handlers beneath one known routing tree, resolves the route policy itself, and invokes authentication in the same handler before forwarding. Integration tests cover missing, wrong, and valid credentials. Future route modules must accept a parent route or register policy data; they must not reopen root routing implicitly.

### Domain-shaped authentication

The origin session payload carried application user fields and was consumed alongside account workflows. A general gateway identity needs only stable edge fields such as subject, tenant, issuer, scopes, and bounded claims. Email verification, repository ownership, subscription state, and similar facts remain domain decisions unless a specific provider maps a stable claim for a coarse policy.

### Shared raw key-value storage

The origin used closely related storage machinery for sessions, request-proof state, OAuth state, and other context. Those records have different atomicity, TTL, confidentiality, and consumption rules. Gateway SPI intentionally exposes none of those storage contracts. The owning external systems define their typed capabilities and plugins translate only final authentication outcomes.

### Framework and provider leakage

Ktor calls, database entities, cloud clients, and product service classes must not appear in `gateway-spi`. Runtime and provider adapters translate at the boundary. Configuration uses stable provider type IDs rather than arbitrary class names.

## Current extraction result

The first vertical slice proves the boundary with:

- five Maven modules and one-way dependency flow;
- strict versioned YAML and a matching public schema;
- explicit anonymous or named authentication policy for every route;
- one built-in API-key provider resolved from an environment secret;
- exact host allowlisting, route matching, prefix rewriting, and static HTTP upstreams;
- defensive request/response header handling;
- bounded pre-forward request buffering and streamed responses;
- stable errors, request IDs, health paths, graceful shutdown, CI, and non-root containers;
- a framework-neutral, integrity-pinned authentication plugin system with lifecycle and health.

This is intentionally not feature parity with `ghostcache-api`. Feature parity would reproduce the coupling the extraction is meant to remove.

## Admission rule for future features

A feature belongs in this repository only when all of the following are true:

1. It is an edge concern shared by unrelated applications.
2. Its behavior can be configured without a GhostCache domain type or workflow.
3. Expected rejection and dependency-outage states can be expressed explicitly.
4. It can be tested without a GhostCache database, cloud account, or private package.
5. Upstream services can still enforce their own domain invariants.
6. Its license and provenance permit inclusion in the Apache-2.0 distribution.

Otherwise it belongs in an upstream service, a deployment repository, or a separately distributed adapter.

## Related decisions

- [Architecture](architecture.md)
- [ADR 0001: Gateway scope](adr/0001-gateway-scope.md)
- [ADR 0002: Explicit route access](adr/0002-explicit-route-access.md)
- [External session authority integration](session-architecture.md)
- [ADR 0003: Provider-specific state boundary](adr/0003-session-code-provenance.md)
