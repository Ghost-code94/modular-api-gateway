# Session Integration Migration

This sequence moves edge authentication to an optional plugin while keeping one external session authority.

## Phase 1: Establish the authority

- Deploy the session-manager service and authoritative store independently.
- Move issuance, rotation, revocation, expiry, cookie policy, and request-proof rules into that system.
- Give the upstream API a narrow client/adapter; do not give it direct store credentials.
- Verify login, logout, expiry, revocation, unsafe-method proof, and authority-outage behavior before adding the gateway plugin.

## Phase 2: Install without selecting

- Publish the gateway plugin separately from the gateway.
- Pin an immutable filename, HTTPS URL when automatic acquisition is desired, and lowercase SHA-256.
- Start the gateway with the plugin artifact configured but leave existing routes on their current auth providers.
- Verify SPI compatibility, provider factory validation, lifecycle cleanup, and readiness in a non-production environment.

Installing the artifact alone must not change a route.

## Phase 3: Dual validation

- Configure a named external provider and select it only on intended routes.
- Set `forwardCredential: true` so the upstream can continue resolving the same credential through its session client.
- Configure a secret-backed upstream request header when the upstream must reject direct, non-gateway traffic.
- Compare gateway and upstream authentication decisions without logging credential or subject values.
- Exercise authority timeouts and outages; both layers must fail closed.

This phase performs two reads in many deployments. It is temporary but gives a reversible cutover while the external session manager remains the single source of truth.

## Phase 4: Decide identity propagation

The current gateway attaches `Identity` only to its local Ktor request context. It does not forward a dynamic caller assertion. A static injected header proves gateway origin, not caller identity.

Keep `forwardCredential: true` when the upstream needs caller identity. Change it to `false` only after introducing and reviewing a signed, audience-bound, replay-aware propagation contract or after confirming the upstream does not need session identity on that route.

## Phase 5: Remove legacy ownership

- Remove session storage and policy implementations from the upstream, retaining only its session-manager client where required.
- Remove direct store credentials from the gateway and upstream.
- Remove obsolete duplicate hydrators and local rotation/revocation logic.
- Keep domain authorization in the upstream.
- Keep rollback pins for both plugin and authority protocol versions.

## Rollback

Rollback is configuration-driven: point affected routes back to the previous named provider or restore the prior pinned plugin version and digest, then restart. Never mark a protected route `anonymous` as a rollback mechanism.

Do not overwrite a cached JAR whose digest differs. Install the intended immutable file under its configured filename or update filename, URL, and digest together.
