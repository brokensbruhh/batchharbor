# Changelog

## [Unreleased]

### Added
- Spring Boot 4.0 and 4.1 are supported and tested. Version 0.2.0 works on them too.

## [0.2.0] - 2026-12-23

### Upgrading from 0.1.0
- If you create the tables with Flyway or Liquibase, or use MySQL, add the new index on `BATCHHARBOR_AUDIT` yourself. With `batchharbor.schema.initialize=true` PostgreSQL gets it at startup.

  ```sql
  -- PostgreSQL
  CREATE INDEX BATCHHARBOR_IX_AUDIT_NODE ON BATCHHARBOR_AUDIT (NODE_ID) WHERE ACTIVE_EXECUTION_ID IS NOT NULL;
  -- MySQL
  CREATE INDEX BATCHHARBOR_IX_AUDIT_NODE ON BATCHHARBOR_AUDIT (NODE_ID, ACTIVE_EXECUTION_ID);
  ```

- If you ran the optional `docs/sql/indexes-postgresql.sql`, drop one index and run the script again. The index has new columns under the same name.

  ```sql
  DROP INDEX CONCURRENTLY BATCHHARBOR_IX_EXECUTION_INSTANCE;
  ```

### Added
- Optional Micrometer meters `batchharbor.executions.stuck`, `batchharbor.nodes.alive`, `batchharbor.live.streams`, `batchharbor.actions` and `batchharbor.actions.duration`.
- Optional Spring Boot health contributor `batchHarbor`.
- CI checks: ESLint, SpotBugs, JaCoCo reports and release packaging.

### Changed
- The live dashboard reads only recent executions between full reads every 5 minutes.
- Metadata queries time out after 10 seconds.
- Each node serves at most 200 open dashboard streams with 32 sender threads.
- The run page reloads only when its own job changes.
- New optional PostgreSQL indexes in `docs/sql/indexes-postgresql.sql`: `(JOB_INSTANCE_ID, JOB_EXECUTION_ID)` and `(JOB_INSTANCE_ID, JOB_NAME)`.

### Security
- Mask secrets via `SecretMasker` before persisting `BATCHHARBOR_EXECUTION_NODE.FAILURE_CAUSE` and `BATCHHARBOR_AUDIT.REASON`.

### Fixed
- A repeated click with the same `Idempotency-Key` could be rejected if the first one finished in between. It now returns the first result.
- Normalize CRLF (`\r\n`) and split `\r` boundaries in the frontend SSE parser (`readEvents`).
- Scope Windows-only `mariaDB4j-db-winx64` test dependency to a Windows-activated Maven profile.
- Add `BATCHHARBOR_IX_AUDIT_NODE` index on `BATCHHARBOR_AUDIT` to speed up `NodeCleanup` queries.

### Documentation
- Translate ADRs (`docs/adr/0001`-`0009`) to English and add UI screenshots to `README.md`.

## [0.1.0] - 2026-12-22

### Added
- `batchharbor-core`: read-only SQL repository for PostgreSQL and MySQL with cursor pagination, `ActionPolicy`, DB-locked idempotent action execution (`STOP`, `RESTART`, `RECOVER`, `ABANDON`), node heartbeats, stuck-execution detection, `GracefulStop`, `NodeCleanup`, and `SecretMasker`.
- `batchharbor-spring-boot-starter`: Spring Boot 4.2 / Spring Batch 6.1 auto-configuration (worker and servlet web modes), `@BatchDataSource` support, isolated functional REST + SSE API, role-based access (`BATCHHARBOR_VIEWER` / `BATCHHARBOR_OPERATOR`), and strict-CSP static UI serving.
- `batchharbor-ui`: embedded React + TypeScript console with timeline tape, needs-attention view, execution detail page with collapsed partitions and skipped-step attribution, confirmation dialogs, and action audit log.
- `batchharbor-demo`: five incident scenarios with Docker Compose setups for PostgreSQL 17 and MySQL 8.4, multi-JVM tests, Playwright E2E suite, and 100k-execution benchmarks.
