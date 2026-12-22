# ADR 0004. Host-isolated HTTP API

Date: 2026-12-22. Status: Accepted.

## Problem

BatchHarbor runs inside a host Spring Boot application that may customize global MVC behavior: `snake_case` JSON naming, omitting null fields, wrapping controller responses in `{code, data}`, or applying a global `@RestControllerAdvice`. A standard `@RestController` would inherit all of these and break the bundled UI.

## Decisions

- Expose endpoints via functional `RouterFunction` routes and a private Jackson `JsonMapper`. Verified by `HostileApplicationConsoleTests` with conflicting JSON settings, response wrappers, global exception handlers, and a catch-all `/**` controller.
- Return RFC 9457 Problem Details for errors. Unexpected exception messages stay in server logs to avoid leaking SQL or hostnames to the browser.
- Separate `ApiModel` DTOs from internal query records so core refactors do not break the JSON contract.
- Keep web auto-configuration optional (`@ConditionalOnWebApplication`) so headless worker nodes only run heartbeats and tracking.

## Secret masking

- Parameter values are masked when their name matches `password`, `secret`, `token`, `key`, `credential`, etc., or any substring configured in `batchharbor.masking.additional-keys`.
- Matching values, `key=value` secret assignments, `Bearer`/`Basic` tokens, and credentials in URLs are also masked in `FAILURE_CAUSE`, `EXIT_MESSAGE`, and audit `REASON`.
- Masking can't catch secrets under arbitrary names; don't put secrets in job parameters.

## Consequences

- Without Spring Security, read endpoints are accessible to anyone who can reach the application (a startup warning is logged).
- With Spring Security present, read endpoints enforce `BATCHHARBOR_VIEWER` (`batchharbor.viewer-role`) or `BATCHHARBOR_OPERATOR` directly inside `ConsoleApi`, even if the host app configured `anyRequest().permitAll()`. Only the static HTML shell and `/api/session` (returning the current username) remain accessible without a console role.
- Servlet Spring MVC only; WebFlux is not supported.
