# ADR 0003: Keep Provider-Specific State Outside Gateway SPI

- Status: Accepted
- Date: 2026-07-14

## Context

The public `session_management_system` is GPL-3.0 and owns stateful authentication behavior. The gateway is Apache-2.0 and intended for applications with unrelated identity systems. Defining session records, stores, expiry, rotation, revocation, or cookie policy in gateway SPI would duplicate authority contracts, couple unrelated users to one model, and blur the license/distribution boundary.

## Decision

Gateway SPI contains only generic request metadata, authentication outcomes, identity, provider factories/bindings, credential disposition, secrets, health, and plugin lifecycle.

The gateway does not copy, translate, or link provider-specific state contracts. The session project may publish a separate `GatewayPluginProvider` under its own license. That plugin can depend on its own client/core and translate authority results to the generic SPI. It is not bundled in the gateway source or binary distribution.

Plugin artifacts are explicit deployment inputs identified by immutable filename and SHA-256. Optional HTTPS acquisition changes neither code trust nor licensing.

This is project policy and not legal advice.

## Consequences

- Gateway core and runtime have no compile or storage dependency on the session system.
- The session project remains authoritative for its models, protocols, lifecycle, and compatibility.
- Operators choose whether to install the separately licensed plugin.
- Other authentication systems implement the same small SPI without inheriting session terminology.
- A plugin is trusted in-process code and requires license, provenance, dependency, and security review.

## Alternatives considered

### Put a general session store in gateway SPI

Rejected. Storage abstractions still encode provider semantics and would make the gateway a second authority contract.

### Bundle the GPL plugin with the Apache gateway

Rejected for the gateway distribution. Separate operator-controlled installation preserves a clear artifact and license boundary.

### Let the gateway connect directly to the authority store

Rejected. It distributes store credentials and policy across processes. Plugins should call the authoritative service through its supported client protocol.
