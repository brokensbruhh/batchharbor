# ADR 0007. Live updates via SSE with a shared poller

Date: 2026-12-22. Status: Accepted.

## Problem

Client-side polling caused every open tab to issue 5 HTTP requests every 5 seconds against the host application's database. Opening 100 tabs should not impose 100x the database load of one tab.

## Decisions

- Use SSE instead of WebSocket. Updates are server-to-client only, and SSE runs over standard HTTP, inheriting Spring Security sessions, cookies, and reverse-proxy routing with no extra dependencies.
- Run a single shared DB poller (`LiveFeed`): one background thread queries the database every 2 seconds only while at least one client is connected. Under slow DB responses, backoff scales to `9x` query duration (capped at 10 s) to keep console DB utilization under 10%.
- Push a new snapshot only when the data changes (ignoring routine heartbeat timestamps and durations, which tick on the client). A dropped message is overwritten by the next snapshot.
- Read counts, latest jobs, recent runs, and stuck runs inside a single `REPEATABLE READ` transaction so header counts cannot contradict the tables below.
- Slow consumers drop intermediate snapshots and receive only the newest pending update.
- Every console has its own sending thread and is disconnected if it does not take a message in 10 seconds, for example on a laptop that went to sleep. With the former pool of 32 threads, 32 such consoles stopped the updates for all, and a single one kept the application from stopping for 38 s, until Tomcat gave up. Now it takes 1 s even with 100 of them.
- Tomcat ignores an interrupt while an HTTP/1.1 write waits for the browser. The write fails only if another interrupt arrives before the next attempt, so `LiveFeed` repeats it for up to 50 ms, for all stuck consoles together. With 100 of them Tomcat needed 2-17 ms, and the last request ended within 50 ms. Another server may ignore the interrupts, so they come from a separate thread and the poller goes on. Closing the response from another thread does not help: it waits for the same socket. With HTTP/2 only the stuck stream ends, other requests of the connection go on.
- Close streams after 5 minutes so reconnecting clients re-validate authentication and roles.
- `LiveFeed` implements `SmartLifecycle` in the default phase so open SSE streams complete before Tomcat's 30 s shutdown wait (container stop dropped to ~1.1 s).
- If a proxy buffers SSE for more than 5 seconds or the stream cap is reached, clients fall back to `GET /api/dashboard` (served from the shared snapshot with a 3 s wait cap so hung DB calls cannot exhaust servlet threads). `GET /api/jobs` uses the same snapshot.
- Read the stream with `fetch` instead of `EventSource`, which hides HTTP status codes and prevents the UI from distinguishing `401` (signed out) and `403` (missing role) from network drops.
- Background tabs release SSE connections when hidden to preserve the browser's 6-connection HTTP/1.1 limit for the host app.

## Measurements

Docker demo on PostgreSQL 17, DB read statements counted from PostgreSQL logs over 10 seconds (4 queries per snapshot):

| Open tabs | DB read queries (10 s) |
|---|---|
| 0 | 0 |
| 1 | ~21 (28 in 13 s) |
| 100 | 24 |

With 100 concurrent tabs, initial snapshots arrived within 1.4 s. Job stop reflected in the UI ~0.1 s after the response (worst case ~2 s).

## Limitations

- Soft cap of 200 concurrent SSE streams per JVM; additional tabs use the `/api/dashboard` fallback. A stream counts until its thread is free.
- The disconnect of a stuck console was tested with Tomcat only, not with Jetty.
- Behind Docker's proxy, closed tabs took up to 25 s to detect on write failure.
- Polling is JVM-local: 5 application replicas with active viewers run 5 independent pollers.
