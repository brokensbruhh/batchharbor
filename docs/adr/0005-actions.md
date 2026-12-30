# ADR 0005. Action execution and database locking

Date: 2026-12-22. Status: Accepted.

## Problem

Spring Batch does not prevent duplicate concurrent restarts: it checks whether a job is running and creates the new execution in separate transactions. Two concurrent clicks on Restart launch two executions that both run to completion. `springBatchItselfRestartsTheSameExecutionTwice` reproduces this on PostgreSQL, MySQL, and MariaDB.

## Decisions

**One active action per execution.** Before executing an action, BatchHarbor inserts an `IN_PROGRESS` row into `BATCHHARBOR_AUDIT` with `ACTIVE_EXECUTION_ID = jobExecutionId`. Because `ACTIVE_EXECUTION_ID` has a `UNIQUE` constraint, concurrent requests across any number of nodes are rejected by the database without an external lock service. Once finished, `ACTIVE_EXECUTION_ID` is cleared to `NULL`.

Execution sequence:

1. Check `Idempotency-Key` in `BATCHHARBOR_AUDIT`; if found, return the existing record.
2. Validate against `ActionPolicy`; require `confirmation = jobName` when a warning applies.
3. Acquire lock via `INSERT` into `BATCHHARBOR_AUDIT`.
4. Re-validate `ActionPolicy` under the lock in case execution state changed.
5. Run the `JobOperator` call, record the outcome, and clear `ACTIVE_EXECUTION_ID`.

- If the node holding an `IN_PROGRESS` lock has an overdue heartbeat (`NodeLiveness.DEAD`), the next caller marks that lock `FAILED` and proceeds.
- If the result cannot be recorded after 10 attempts or 2 seconds, the node tries again every 2 seconds until it is recorded or the node shuts down. The caller gets the action as `IN_PROGRESS`. See also [ADR 0011](0011-lost-database.md).
- `RECOVER` is denied while the node is alive, unless that node has set `FINISHED_AT` and the status is still running. See below.
- `RECOVER` on a dead node requires confirmation if `BATCH_STEP_EXECUTION.LAST_UPDATED` is later than the last heartbeat by more than half of `stale-after`. A node that has died could not save a step that late, because `heartbeat.interval` is at most half of `stale-after`. Failed steps are ignored, since `JobOperator.recover` updates them too.
- `JobOperator.restart` typically blocks until job completion, so restarts execute on a dedicated thread pool (`batchharbor.actions.pool-size`, no queue) and return as soon as `NodeTrackingListener.beforeJob` reports the new execution ID.
- Actions default to disabled and require both `batchharbor.actions.enabled=true` and Spring Security with `BATCHHARBOR_OPERATOR` (checked via Servlet API).
- If a risk appears between step 2 and step 4, the `IN_PROGRESS` row is deleted (`cancel()`) so the operator can confirm with the same `Idempotency-Key`.
- `RESTART` requires confirmation if a tasklet will repeat its work after a stop or after `RECOVER`, because nobody knows how much of it is done. After an ordinary failure the dialog only names such steps: their transaction is rolled back, and a name to type on every restart would teach people not to read the warnings.
- `RECOVER` marks the running steps as `FAILED`, but their exit code stays `EXECUTING`, as it was at the start. This is how BatchHarbor tells them from steps that failed on their own. The exit code of the job does not help: it is `UNKNOWN` after a crash, `STOPPED` if somebody pressed Stop before it, and `FAILED` if only a remote worker died. Spring Batch also puts `batch.recovered` into the execution context, but does not save it (6.1.1).
- Steps with the status `ABANDONED` are not repeated. Spring Batch sets it when the flow of a job goes on after a failed step.
- If deserializing step metadata fails (e.g. missing class on this node), the same rules apply: a warning says that the steps could not be read, instead of silently assuming no tasklets.
- On startup, `heartbeat.stale-after` must be at least `2 * heartbeat.interval` so live nodes are never misclassified as dead between beats.
- Audit and heartbeat writes run in dedicated `TransactionTemplate` transactions so `auto-commit=false` pools do not silently drop writes.
- The heartbeat uses the application pool. If the pool gives no connection, the heartbeat copies the HikariCP settings (`HikariConfig.copyStateTo`), opens one connection, updates `HEARTBEAT_AT` and closes it. A permanent connection was rejected because it occupies the database all the time, and a direct heartbeat takes only 35 ms, at most once every 40 seconds with the default settings. `DataSourceBuilder.derivedFrom` was rejected because it loses the schema and driver properties and fails with a routing data source.

## Concurrent schema initialization

On PostgreSQL, `CREATE TABLE IF NOT EXISTS` fails if another node creates the same table concurrently. `SchemaInitializer` retries up to 10 times with linear backoff (`SchemaInitializerTests`). In production, use Flyway or Liquibase instead.

## Workaround: `StopRequest` avoids step row lock conflicts

Browser E2E testing caught occasional `FAILED` runs after clicking Stop.

In Spring Batch 6.1.1, `JobOperator.stop` updates `BATCH_JOB_EXECUTION` and, when the `Job` bean is present in the same JVM, also updates running rows in `BATCH_STEP_EXECUTION` outside a single transaction. If a chunk step commits concurrently, one of the two fails with `OptimisticLockingFailureException`, marking a healthy job `FAILED` or failing the operator's Stop request.

To avoid that, `StopRequest` passes a shallow copy of `JobExecution` to `JobOperator.stop` that drops ordinary chunk steps (they already see the stop on chunk commit) and keeps only `StoppableTasklet` or steps overriding `StoppableStep.stop`. If Stop still hits a concurrency conflict after the execution is already `STOPPED`, the action is recorded as `SUCCEEDED`. Verified by `stopNeverBreaksAStepThatSavesItsProgress` (20 concurrent high-frequency chunk jobs across PostgreSQL, MySQL, and MariaDB).

Because of this, if a worker dies between Stop and chunk completion, the job ends up `STOPPED` while its step stays `STARTED`, which Spring Batch refuses to restart. `ActionPolicy` therefore permits `RECOVER` on a `STOPPED` execution when a step is still running and the node is dead.

## Job end that Spring Batch could not save

`AbstractJob.execute` sets the end time, saves the execution, calls `afterJob` and saves the execution again. If the first save fails, `afterJob` is not called. The execution stays `STARTED` in the database, its node is alive, and before 0.2.2 nothing could be done with it until the node was restarted.

`JobEndWatch` checks the jobs of its JVM every `heartbeat.interval` and sets `FINISHED_AT` for a job that is over:

- The end time is set, but `afterJob` was not called within `heartbeat.stale-after`. Until then Spring Batch may still wait for a connection.
- `afterJob` was called, but a listener of the application threw an exception, so the remaining listeners were skipped. Spring Batch saves the execution once more after that, which changes its version.
- `NodeTrackingListener.afterJob` could not write to the database.

Spring Batch saves the status before `FINISHED_AT` is set. So a running status together with `FINISHED_AT` means that the end was lost: the state is `STUCK`, and `RECOVER` is allowed on a live node. A job that still works has no end time and cannot get `FINISHED_AT`.

A check of the job thread was rejected, because threads of a pool stay alive after the job.

`JobEndWatch` also records the node of a running job if `beforeJob` could not, for example because all connections were in use. Without the node the job looks `RUNNING` even after its JVM is gone.

Only one thread at a time writes about a job: a node recorded after the end would erase `FINISHED_AT`. The job does not wait for its turn: if `JobEndWatch` is busy with the node, it records the end too.

A missing table or missing rights are the only errors after which a job is forgotten. In 0.2.2 such jobs were kept and tried again forever.

## Limitations

- The lock only coordinates BatchHarbor consoles, not external schedulers restarting the same execution at the same millisecond.
- A node stalled longer than `stale-after` (e.g. long GC pause) that wakes up mid-restart has a narrow split-brain window before `JobOperator.restart`.
- Action failure messages store only the root exception class name to avoid leaking job parameters into the audit table.
