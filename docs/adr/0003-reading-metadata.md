# ADR 0003. Reading metadata with custom SQL

Date: 2026-12-22. Status: Accepted.

## Decisions

- Query Spring Batch metadata directly via `JdbcClient`: the Spring Batch API lacks multi-criteria filtering and cursor pagination. BatchHarbor never writes to `BATCH_*` tables.
- Compute and filter by derived `ExecutionState` rather than raw `BatchStatus`, using node liveness for `STUCK` and `STOPPING`.
- Use keyset pagination on `JOB_EXECUTION_ID` instead of `OFFSET`.
- Convert Spring Batch's zone-less `TIMESTAMP` values using `batchharbor.time-zone` (defaults to the console JVM time zone; configure explicitly if workers run in another zone).
- Read `spring.batch.jdbc.table-prefix` and validate it against `[A-Za-z0-9_.]*` before interpolating table names into SQL.

## Benchmarks

Dataset: 100,000 job executions, 1,000,000 step executions, 300,000 parameters.
Hardware: AMD Ryzen 5 5600 (6 cores), 32 GB RAM, Windows 10 Pro (Docker Desktop).
Values are medians of 15 runs in milliseconds (without optional indexes -> with `docs/sql` indexes). Databases ran locally on the same host, so PostgreSQL and MySQL numbers should not be compared directly.

### SQL repository (`QueryBenchmark`)

| Query | PostgreSQL | MySQL 8.4 |
|---|---|---|
| First page | 1 -> <1 | 1 -> 1 |
| Deep page | <1 -> <1 | 1 -> 1 |
| Single job filter | 1 -> 1 | 23 -> 22 |
| Failed filter | 1 -> <1 | 2 -> 1 |
| Stuck filter | 10 -> <1 | 30 -> <1 |
| Execution details | 114 -> <1 | 2 -> 2 |
| State overview | 36 -> 6 | 22 -> 1 |
| Job list | 59 -> 57 | 100 -> 96 |

Reproduce (requires Docker): `mvnw test -pl batchharbor-core -Dtest=QueryBenchmark`.

The optional indexes help most on PostgreSQL, which does not automatically index foreign key columns in Spring Batch's default DDL.

### End-to-end with API and browser UI

Same 100k dataset in Docker Compose, measured in Microsoft Edge 159 (median of 15 runs, ms, before -> after indexes):

| Metric | PostgreSQL 17 | MySQL 8.4 |
|---|---|---|
| **Screen: execution list** | 41 -> 39 | 45 -> 43 |
| **Screen: execution details** | 118 -> 34 | 34 -> 37 |
| API: first page | 9 -> 6 | 8 -> 6 |
| API: deep page | 7 -> 5 | 6 -> 5 |
| API: single job filter | 8 -> 6 | 31 -> 30 |
| API: failed filter | 26 -> 12 | 7 -> 6 |
| API: stuck filter | 16 -> 5 | 37 -> 5 |
| API: execution details | 68 -> 6 | 7 -> 7 |
| API: state overview | 21 -> 11 | 31 -> 6 |
| API: job list | 55 -> 48 | 137 -> 129 |

Screen time is measured from navigation to the first rendered table row (static assets cached; initial list served from the shared dashboard snapshot). Worst single run out of 15 was 180 ms. Reproduction instructions: [batchharbor-demo/bench](../../batchharbor-demo/bench/README.md).

The slowest query is the distinct job list for the filter dropdown, which scans the execution history even with indexes.

## MySQL optimizer pitfall

The first page initially took 270 ms on MySQL 8.4. `EXPLAIN ANALYZE` showed MySQL choosing a hash join against the small `BATCHHARBOR_NODE` table, losing primary-key order and filesorting the entire history. Adding the `/*+ NO_BNL() */` optimizer hint fixed it.

A single 408 ms outlier occurred once later and did not reproduce across 15 statistics recalculations and 10 index rebuild cycles. Keeping `LEFT JOIN` on `BATCH_JOB_INSTANCE` prevents MySQL from driving the join from the instance table. If slow pages come back, inspect `EXPLAIN ANALYZE` first.
