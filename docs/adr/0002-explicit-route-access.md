# ADR 0002: Require Explicit Route Access Policy

- Status: Accepted
- Date: 2026-07-14

## Context

Security regressions often come from defaults applied outside the route definition. A newly added route can become public because authentication was installed around the wrong routing scope, because a provider name was misspelled, or because a global default silently changed.

A public gateway must make route exposure reviewable from configuration and must reject unresolved security references before binding.

## Decision

Every route must contain `policies.auth`. The value is either:

- the reserved literal `anonymous`; or
- the ID of a configured authentication provider.

There is no default value for route authentication. Unknown provider IDs and unsupported provider types fail startup. Runtime provider unavailability fails a protected request closed with `503`; missing or invalid credentials produce `401`.

Provider-declared credential headers and cookies are removed before forwarding unless the route explicitly sets `forwardCredential: true`.

Plugin-supplied authenticators must also be named providers. Merely installing a plugin must not change an existing route from anonymous to protected or from one provider to another.

## Consequences

- Public access is visible as `auth: anonymous` in every route review.
- Adding a protected route requires its provider to exist and initialize successfully.
- Configuration is slightly more verbose.
- A provider outage cannot silently downgrade a route to anonymous access.
- Provider changes can be audited independently from upstream application code.
- The schema and Kotlin model must continue testing that this field is required.

## Alternatives considered

### Default every route to anonymous

Rejected. A missing policy becomes unintended public exposure.

### Default every route to a global provider

Rejected. A global change has a wide blast radius, and genuinely public routes become implicit exceptions. It also makes multi-provider routing less reviewable.

### Infer authentication from path prefixes

Rejected. Paths are domain conventions rather than a security contract, and overlapping routes make inference brittle.

### Let upstreams handle all authentication

Rejected as the only model. Upstreams still need defense in depth, but an explicit edge policy reduces unnecessary exposure and credential forwarding. Developers can choose `anonymous` when upstream-only authentication is intentional.
