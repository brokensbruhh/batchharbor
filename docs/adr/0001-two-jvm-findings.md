# ADR 0001. Job actions and two-JVM behavior

Date: 2026-12-22. Status: Accepted.

Verified against Spring Batch 6.1.1, Spring Boot 4.2.1, PostgreSQL, MySQL 8.4, and MariaDB 11.4 (with the MySQL driver and schema). Integration tests spawn a second JVM via `AbstractTwoJvmTests` in `batchharbor-demo`.

## Test findings

| Question | Result |
|---|---|
| Does the tracking listener attach to all jobs automatically? | Yes, via `BeanPostProcessor` for `AbstractJob` subclasses. Non-`AbstractJob` beans log a warning. |
| Does `stop` halt a job running in another JVM? | Yes, at the next chunk boundary. |
| Does `restart` resume from the last committed position? | Yes, no lost or duplicated records. |
| Does `JobOperator.restart` block the calling thread? | Yes, until the job finishes. BatchHarbor runs restarts on a dedicated thread pool. |
| What happens after a JVM crash (`kill -9` / `Runtime.halt`)? | The run remains `STARTED` indefinitely and Spring Batch refuses to restart it. |
| Does `recover` followed by `restart` work after a crash? | Yes, all rows are processed without duplicates. |

## Two unexpected behaviors

**1. `STOPPED` is written before the job actually stops.** `JobOperator.stop` immediately sets `STATUS = STOPPED` and `END_TIME`, while the worker JVM is still finishing its active chunk. Spring Batch already allows a `restart` in that window, causing duplicate processing of the in-flight chunk. A primary key catches it in tests, but external HTTP calls or emails would fire twice.

**2. Calling `recover` on a live job corrupts its status.** The running JVM fails with `OptimisticLockingFailureException` and the execution transitions to `UNKNOWN`. Spring Batch refuses to recover or restart `UNKNOWN` executions.

## Tasklet steps

Tested with a long-running `Tasklet` (not `StoppableTasklet`) that writes outside the step transaction:

- **`stop` does not interrupt it.** The tasklet runs to completion, yet the execution ends in `STOPPED` and a subsequent `restart` repeats the entire tasklet.
- **`recover` + `restart` on a live tasklet runs two copies concurrently.** Unlike chunk steps, there is no optimistic version conflict to abort the original execution.

In the UI: warn and ask for confirmation before restarting an execution with an interrupted tasklet.

## Concurrent job starts on PostgreSQL

Spring Batch creates new job executions inside a `SERIALIZABLE` transaction. When two nodes start **any** jobs at the same instant, PostgreSQL can reject one with `CannotAcquireLockException`. No execution row is created, so retrying is safe only after verifying that no newer execution appeared (the same exception can also occur when a job finishes).

## Decisions

- Record true completion time in `BATCHHARBOR_EXECUTION_NODE.FINISHED_AT` from `afterJob`.
- Block or require confirmation for `restart` while the owning node is alive and `FINISHED_AT` is null.
- Allow `recover` only when the owning node is dead (or with explicit confirmation when unknown).
- Run heartbeats and execution tracking without requiring Spring MVC, since worker nodes are often headless.

## Tradeoffs

- If a DB error prevents writing `FINISHED_AT`, `restart` requires manual confirmation while the node stays alive.
- A narrow race window remains between the liveness check and execution; `BATCHHARBOR_AUDIT.ACTIVE_EXECUTION_ID` blocks concurrent actions from the console.

## Not tested

- Asynchronous `JobOperator` launch race ([spring-batch#5106](https://github.com/spring-projects/spring-batch/issues/5106)).

## Partitioned steps and `@BatchDataSource`

- **Partitions:** Cross-JVM `stop` halts active partitions at chunk boundaries; already-completed partitions are skipped on restart. After a worker crash, `recover` + `restart` completes all 240/240 rows without loss or duplication.
- **Tasklet partitions:** Restarting repeats the partition from scratch and triggers a confirmation warning.
- **Dedicated metadata database (`@BatchDataSource`):** `BATCHHARBOR_*` tables, reads, restarts, and audit logs use the batch datasource rather than the primary business datasource.
