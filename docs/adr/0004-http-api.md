# ADR 0004. Host-isolated HTTP API

Date: 2026-12-22. Status: Accepted.

## Problem

BatchHarbor runs inside a host Spring Boot application that may customize global MVC behavior: `snake_case` JSON naming, omitting null fields, wrapping controller responses in `{code, data}`, or applying a global `@RestControllerAdvice`. A standard `@RestController` would inherit all of these and break the bundled UI.

## Decisions

- Expose endpoints via functional `RouterFunction` routes and a private Jackson `JsonMapper`. Verified by `HostileApplicationConsoleTests` with conflicting JSON settings, response wrappers, global exception handlers, and a catch-all `/**` controller.
- Return RFC 9457 Problem Details for errors. Unexpected exception messages stay in server logs to avoid leaking SQL or hostnames to the browser.
- Separate `ApiModel` DTOs from internal query records so core refactors do not break the JSON contract.
- Keep web auto-configuration optional (`@ConditionalOnWebApplication`) so headless worker nodes only run heartbeats and tracking.

## Actions from other sites

An action needs the `Idempotency-Key` header, and a page of another site can send it only if CORS allows that. But some applications turn CSRF protection off and open CORS for every site, cookies included. Then any page could restart jobs on behalf of an operator who has opened it.

So an action is also rejected if the `Sec-Fetch-Site` header is anything but `same-origin` or `none`. Browsers send this header over HTTPS and to localhost, and a page cannot change it. Comparing `Origin` with the address of the server would work over plain HTTP too, but behind a proxy these are often different.

`GET /session` is open to everybody, because the page has to know who has signed in. It returns the CSRF token only to a user who can act. Spring Security keeps the token in the HTTP session, so a robot without cookies would create a new session with every request.

## Secret masking

- Parameter values are masked when their name matches `password`, `secret`, `token`, `key`, `credential`, etc., or any substring configured in `batchharbor.masking.additional-keys`.
- Matching values, `key=value` secret assignments, `Bearer`/`Basic` tokens, credentials in URLs, and signatures of temporary links are also masked in `FAILURE_CAUSE`, `EXIT_MESSAGE`, and audit `REASON`.
- Masking can't catch secrets under arbitrary names; don't put secrets in job parameters.

## Consequences

- Without Spring Security, read endpoints are accessible to anyone who can reach the application (a startup warning is logged).
- With Spring Security present, read endpoints enforce `BATCHHARBOR_VIEWER` (`batchharbor.viewer-role`) or `BATCHHARBOR_OPERATOR` directly inside `ConsoleApi`, even if the host app configured `anyRequest().permitAll()`. Only the static HTML shell and `/api/session` (returning the current username) remain accessible without a console role.
- Servlet Spring MVC only; WebFlux is not supported.
