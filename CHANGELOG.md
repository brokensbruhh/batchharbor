# Changelog

## [Unreleased]

### Security
- Mask secrets via `SecretMasker` before persisting `BATCHHARBOR_EXECUTION_NODE.FAILURE_CAUSE` and `BATCHHARBOR_AUDIT.REASON`.

### Fixed
- Normalize CRLF (`\r\n`) and split `\r` boundaries in the frontend SSE parser (`readEvents`).
- Scope Windows-only `mariaDB4j-db-winx64` test dependency to a Windows-activated Maven profile.
- Add `BATCHHARBOR_IX_AUDIT_NODE` index on `BATCHHARBOR_AUDIT` to speed up `NodeCleanup` queries. Existing MySQL installations upgrading from `0.1.0` should run `CREATE INDEX BATCHHARBOR_IX_AUDIT_NODE ON BATCHHARBOR_AUDIT (NODE_ID, ACTIVE_EXECUTION_ID);` manually.

### Documentation
- Translate ADRs (`docs/adr/0001`-`0009`) to English and add UI screenshots to `README.md`.

## [0.1.0] - 2026-12-22

### Added
- `batchharbor-core`: read-only SQL repository for PostgreSQL and MySQL with cursor pagination, `ActionPolicy`, DB-locked idempotent action execution (`STOP`, `RESTART`, `RECOVER`, `ABANDON`), node heartbeats, stuck-execution detection, `GracefulStop`, `NodeCleanup`, and `SecretMasker`.
- `batchharbor-spring-boot-starter`: Spring Boot 4.2 / Spring Batch 6.1 auto-configuration (worker and servlet web modes), `@BatchDataSource` support, isolated functional REST + SSE API, role-based access (`BATCHHARBOR_VIEWER` / `BATCHHARBOR_OPERATOR`), and strict-CSP static UI serving.
- `batchharbor-ui`: embedded React + TypeScript console with timeline tape, needs-attention view, execution detail page with collapsed partitions and skipped-step attribution, confirmation dialogs, and action audit log.
- `batchharbor-demo`: five incident scenarios with Docker Compose setups for PostgreSQL 17 and MySQL 8.4, multi-JVM tests, Playwright E2E suite, and 100k-execution benchmarks.
