# Security Policy

## Supported versions

| Version | Supported |
|---|---|
| `0.3.x` | Yes |
| `0.2.x` and older | No |

## Reporting a vulnerability

Report security bugs privately via GitHub (`Security` -> `Advisories` -> `Report a vulnerability`) instead of opening a public issue.

Include:

- Affected version and Spring Boot / Spring Batch versions
- Steps to reproduce or a minimal test case
- Expected impact

## Security design notes

- Mutating actions (`stop`, `restart`, `recover`, `abandon`) are disabled by default (`batchharbor.actions.enabled=false`) and refuse to activate unless Spring Security is present.
- When Spring Security is configured, read access requires `BATCHHARBOR_VIEWER` or `BATCHHARBOR_OPERATOR`, and actions require `BATCHHARBOR_OPERATOR` plus CSRF / `Idempotency-Key` protection. Over HTTPS, actions sent by a page of another site are rejected even if the application allows them with CORS.
- `SecretMasker` catches common secret patterns, not everything. Don't put credentials in job parameters or audit reasons.
