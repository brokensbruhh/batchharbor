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

### One million executions (2026-12-30)

Dataset: 1,000,000 job executions, 10,000,000 step executions, 3,000,000 parameters, 202 jobs. One job owns half of the history, one ran 22 times a year ago, the others ran about 2,500 times each. 2% of the executions failed, 5 are running and 10 are stuck.
PostgreSQL 17 and MySQL 8.4 in Docker with the data in memory. Medians in milliseconds, 0.3.1 -> 0.3.2, with the optional indexes.

| Query | PostgreSQL 17 | MySQL 8.4 |
|---|---|---|
| First page | 1.3 -> 1.4 | 1.4 -> 1.4 |
| Job with half of the history | 1.4 -> 2.4 | 3597 -> 2.6 |
| Job with 2,500 executions | 88 -> 28 | 20 -> 22 |
| Job with 22 executions a year ago | 369 -> 2.5 | 1.2 -> 2.7 |
| Unknown job | 361 -> 1.2 | 0.9 -> 1.4 |
| Failed executions of the most frequent job | 81 -> 2.9 | 1.8 -> 4.4 |
| One day 200 days ago | 50 -> 1.9 | 5.6 -> 1.9 |
| Stopped filter | 83 -> 2.0 | 1.3 -> 1.6 |
| Stuck filter | 1.1 -> 0.7 | 1.1 -> 1.1 |
| Execution details | 2.8 -> 2.7 | 3.0 -> 2.8 |
| State overview | 7.1 -> 2.5 | 11 -> 6.0 |
| Shared snapshot, every 2 s | 19 -> 15 | 31 -> 22 |
| Job list, at the start and every 5 min | 232 -> 222 | 1323 -> 1301 |
| Cleanup after 200,000 deleted executions | 20,400 -> 1,200 | 78,600 -> 2,800 |

What changed:

- A page is found by ids first, the other columns are joined after `LIMIT`. A sort no longer carries the joined rows of the whole range.
- A job with up to 1,000 instances is found by their ids. PostgreSQL cannot tell from the name that a job is rare and used to walk the whole primary key. For other jobs the history is read from the newest execution. MySQL needs `STRAIGHT_JOIN` for that, it may begin with half a million instances and sort them.
- The overview counts finished executions without the node tables. Only `STARTING`, `STARTED`, `STOPPING` and `STOPPED` need a join. For the old query PostgreSQL sometimes read the whole `BATCHHARBOR_EXECUTION_NODE`, then it took 37 ms. The new one has two parts, so without the indexes it scans the table twice (59 -> 81 ms on PostgreSQL, 199 -> 308 ms on MySQL). The snapshot makes up for it: it reads the list of stuck executions only if the overview counted any.
- Statuses and states are constants in the SQL. With parameters PostgreSQL switched to a generic plan after several calls on one connection, and the failed filter went from 4 to 85 ms.
- If the job list does not fit into the 10 s query timeout, the snapshot shows the jobs of the newest 100,000 ids and tries the full scan again in 5 minutes. The scan has a time limit of its own, so slow counts do not cost the list of jobs.
- The cleanup continues from the last id instead of searching from the beginning for every 1,000 rows.

Indexes that did not help and were not added: `(CREATE_TIME, JOB_EXECUTION_ID)` on PostgreSQL (0.5 ms with and without it, 40% larger), `(JOB_NAME, JOB_INSTANCE_ID)` on PostgreSQL (the unique index on `JOB_NAME` and `JOB_KEY` is enough), `(JOB_INSTANCE_ID, JOB_NAME)` on MySQL (no difference).

`QueryBenchmark` creates a similar history with `-Dbench.executions=1000000`.

## MySQL optimizer pitfall

The first page initially took 270 ms on MySQL 8.4. `EXPLAIN ANALYZE` showed MySQL choosing a hash join against the small `BATCHHARBOR_NODE` table, losing primary-key order and filesorting the entire history. Adding the `/*+ NO_BNL() */` optimizer hint fixed it.

A single 408 ms outlier occurred once later and did not reproduce across 15 statistics recalculations and 10 index rebuild cycles. Keeping `LEFT JOIN` on `BATCH_JOB_INSTANCE` prevents MySQL from driving the join from the instance table. If slow pages come back, inspect `EXPLAIN ANALYZE` first.
