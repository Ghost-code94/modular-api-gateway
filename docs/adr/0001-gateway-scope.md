# ADR 0001: Keep the Gateway Domain-Neutral

- Status: Accepted
- Date: 2026-07-14

## Context

`ghostcache-api` combines edge concerns with a large business-facing application surface: domain routes, persistence, billing, media, account workflows, external integrations, and product-specific security decisions. Calling the whole process an API gateway makes reuse difficult because a developer must inherit GhostCache's domain and deployment assumptions.

The new public repository needs to serve applications beyond GhostCache. Its configuration and extension interfaces should allow different domains, identity systems, security policies, stores, and infrastructure without editing gateway core.

## Decision

The project is a domain-neutral reverse proxy and reusable edge-policy host.

The core may own:

- validated route matching and upstream selection;
- generic authentication and coarse authorization phases;
- proxy header and credential policy;
- rate-limit, health, secret, and generic authentication-plugin contracts;
- request correlation, stable edge errors, and bounded operational telemetry.

The core will not own:

- GhostCache or another product's domain models and routes;
- database access or business transactions;
- password, OAuth callback, account, billing, or media workflows;
- object-level domain authorization;
- product deployment resources.

Upstream services remain independently responsible for their business invariants and authorization. A domain-specific distribution may compose this gateway with modules and configuration, but product code does not move into the generic modules.

## Consequences

- The gateway can be published and reasoned about without GhostCache infrastructure.
- Domain workflows move behind HTTP upstream boundaries rather than being converted into generic-looking gateway abstractions.
- Some in-process calls become network calls and need explicit timeout, identity, and failure policies.
- A feature useful to one product must demonstrate a reusable edge concern before entering an SPI.
- Developers retain freedom to choose domain, auth service, session store, and infrastructure.

## Alternatives considered

### Make every GhostCache component configurable

Rejected. Configuration does not remove domain coupling when the binary still contains product entities, persistence code, and workflows. It also creates a very large and unstable extension surface.

### Keep a general gateway inside `ghostcache-api`

Rejected. Module boundaries inside the product repository would still tie releases, licensing, tests, and contribution history to the application.

### Adopt an existing gateway without extracting anything

Not selected for this effort. Existing gateways should still be evaluated before production adoption, but this repository is intended to provide a small JVM-native routing and plugin architecture. Its scope must remain narrow enough that replacing it remains possible.
