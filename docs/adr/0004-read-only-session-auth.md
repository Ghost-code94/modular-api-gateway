# ADR 0004: Use External Authentication Plugins

- Status: Accepted and implemented
- Date: 2026-07-14

## Context

The gateway needs optional provider integrations without making core depend on provider protocols or state. A stateful browser authority may need to authenticate a credential and reject an unsafe request proof, while another gateway deployment may use only API keys. Installing an integration must not silently alter routes.

## Decision

The executable loads only explicitly configured, SHA-256-pinned plugin JARs. Each JAR exposes one `GatewayPluginProvider` through `ServiceLoader`, declares its SPI version and provider types, and supplies factories that validate string options and create generic bindings.

A binding provides an `Authenticator`, optional challenge, credential disposition, health contributors, and optional closeable. Generic results distinguish authenticated, missing, invalid, forbidden, and unavailable outcomes. Provider-specific policy vocabulary remains inside the plugin.

Routes opt in by naming a configured provider. Installing a JAR or creating a provider does not affect routes using `anonymous` or another provider.

For an external session authority, the plugin may validate credentials and
request proofs. A plugin may also expose optional `SessionOperations` so an
embedded host can delegate issue, clear, cookie-expiry, and subject-revocation
work back to the same authority-owned code. Gateway core has no session storage,
cookie algorithm, Redis keyspace, or persistence privilege.

## Consequences

- Provider systems release independently from the gateway.
- Protected traffic depends on plugin and authority availability and fails closed.
- Plugin code is trusted in-process code, not sandboxed code.
- Lifecycle, health, option validation, credentials, and resource cleanup have one generic integration path.
- Upstreams can continue defense-in-depth validation by setting `forwardCredential: true` during migration.
- Removing duplicate upstream validation requires a future reviewed identity propagation design; static edge headers alone are not caller identity.

## Alternatives considered

### Compile every supported provider into the gateway

Rejected. It couples releases, dependencies, licenses, and attack surface to integrations unused by most deployments.

### Make plugin installation implicitly protect matching paths

Rejected. Route exposure must remain explicit and reviewable.

### Forward a plain identity header after plugin success

Rejected. Without signing, audience binding, replay policy, and a protected transport boundary, it is too easy to misinterpret as trustworthy caller identity.
