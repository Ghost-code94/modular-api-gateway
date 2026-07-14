# Security Policy

## Supported versions

The project has not published a stable release. Security fixes are currently made on the default branch. Pre-release snapshots are not guaranteed to receive backports.

When releases begin, this section will list supported release lines explicitly.

## Reporting a vulnerability

Do not open a public issue for a suspected vulnerability.

Use GitHub's private vulnerability reporting for this repository:

<https://github.com/Ghost-code94/modular-api-gateway/security/advisories/new>

Include the affected revision, deployment assumptions, reproduction steps, impact, and any suggested mitigation. Remove real credentials, session identifiers, customer data, and access tokens from the report.

If private vulnerability reporting is unavailable, contact the maintainers privately through the contact method listed on the repository owner's GitHub profile and ask for a secure reporting channel. Do not send exploit details through a public discussion.

Maintainers will acknowledge a report when it is reviewed, coordinate validation and remediation privately, and publish an advisory when a fix is available. No fixed response-time commitment is made while the project is maintained on a best-effort basis.

## Security-relevant scope

Reports are especially useful for:

- authentication bypass or credential forwarding errors;
- host, route, or method matching bypasses;
- request smuggling and hop-by-hop header handling;
- server-side request forgery through configuration or request-controlled targets;
- session isolation, expiry, replay, or concurrency flaws;
- secret exposure in errors, logs, configuration, or build output;
- denial of service through unbounded request or response processing;
- unsafe defaults that contradict the documented security model.

The current limitations in [docs/security-model.md](docs/security-model.md) are not automatically vulnerabilities. A bypass of a documented control, an undocumented unsafe behavior, or a practical escalation caused by a limitation should still be reported privately.

## Deployment responsibility

This project does not currently terminate TLS, authenticate management endpoints, process trusted proxy headers, or provide a web application firewall. Operators must place it in an appropriate network boundary and review [docs/security-model.md](docs/security-model.md) before production use.

