# Contributing

Thank you for helping build a domain-neutral API gateway. This repository is intentionally strict about behavior, security boundaries, and claims made in documentation.

## Before starting

- Search existing issues and pull requests before proposing a duplicate change.
- Open a design issue before changing a public SPI, configuration shape, request-routing behavior, or security default.
- Use the security reporting process in [SECURITY.md](SECURITY.md) for vulnerabilities. Do not discuss an unpatched vulnerability in a public issue.
- Keep domain workflows, product entities, and vendor-specific assumptions out of the gateway core.

## Development environment

Required tools:

- JDK 21
- The included Maven wrapper, or Maven 3.9 or newer
- Git

Run the full local check from the repository root:

```bash
./mvnw verify
```

Run one module and its required reactor dependencies:

```bash
./mvnw -pl gateway-core -am test
```

Build the executable:

```bash
./mvnw -pl gateway-app -am package
```

## Change standards

- Add focused tests for behavior changes and regressions.
- Keep Kotlin source compatible with the configured JDK and Kotlin versions.
- Treat unknown configuration as an error; do not introduce silent fallback for security-sensitive fields.
- Require route access policy explicitly. New routes must choose `anonymous` or a named authentication provider.
- Never log credentials, cookies, session identifiers, authorization headers, secret references that reveal secret material, or request/response bodies by default.
- Preserve the dependency direction documented in [docs/architecture.md](docs/architecture.md).
- Mark contract-only and planned capabilities clearly. Do not document an SPI as a runtime feature until the executable invokes it.
- Update `CHANGELOG.md` and relevant documentation in the same pull request.

## Public contracts

Changes to `gateway-spi` and versioned configuration are compatibility-sensitive. A proposal should explain:

- the concrete use case;
- failure and unavailable states;
- concurrency or atomicity expectations;
- secret and personally identifiable information handling;
- backward compatibility and migration;
- test strategy;
- why an existing contract cannot express the behavior.

Avoid adding a generalized abstraction for a single implementation. Add an SPI when at least two realistic implementations need a stable boundary or when isolating a security-critical dependency is itself valuable.

## Session contributions

The session SPI and future session provider must remain independently authored. Do not copy, translate, or adapt source code from `session_management_system` or another incompatibly licensed project. Do not add `dual-session-core` or `dual-session-ktor` as dependencies to an Apache-licensed module.

A compatibility component that intentionally links to GPL software must be proposed separately, receive a license review, and must not be included in the Apache-licensed distribution. See [ADR 0003](docs/adr/0003-session-code-provenance.md).

## Pull requests

A pull request should be small enough to review and should include:

- a concise problem statement and behavioral summary;
- tests or an explanation of why no test is applicable;
- documentation and configuration examples when public behavior changes;
- security and operational impact;
- migration notes for a breaking change.

Maintainers may ask for a decision record when a change affects project boundaries or long-lived contracts.

## Licensing

Unless explicitly stated otherwise, a contribution intentionally submitted to this repository is provided under the Apache License, Version 2.0, in accordance with Section 5 of that license. Do not submit code you do not have the right to license.
