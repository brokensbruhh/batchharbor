# ADR 0009. Graceful shutdown and node cleanup

Date: 2026-12-22. Status: Accepted.

## Graceful shutdown

Executions get stuck in `STARTED` not only on hard crashes, but also on routine deployments when the datasource closes mid-chunk before Spring Batch can persist completion (`GracefulStopTests.withoutItTheJobStaysStartedForever`).

- `JobExecutionShutdownHook` from Spring Batch is not enough. The JVM runs all shutdown hooks at the same time, so Spring Boot may close the connection pool after the hook has saved the job and before it saves the step. Then the job is `STOPPED`, its step is still `STARTED`, and a restart is refused (`GracefulStopTests.hookOfSpringBatchMayLeaveTheStepStarted`). Nobody waits for the chunk either.
- `GracefulStop` signals active jobs on this JVM before datasource teardown and waits for them to commit and stop so they can resume from the saved position. In Docker Compose, a container with an active chunk job stopped in 1.4-1.7 s with status `STOPPED`.
- `batchharbor.shutdown.stop-jobs` defaults to `false` so adding the starter doesn't change how the host app shuts down unless enabled. Jobs restarted via BatchHarbor's own thread pool are always stopped on shutdown.
- Shutdown stops go through `ActionService` (same policy, lock, and audit log) under actor `BatchHarbor` with reason `"The application is shutting down"`.
- Wait time is bounded by `batchharbor.shutdown.timeout` (default `20s`). Standard tasklets cannot be interrupted and may exceed the timeout, but the execution is still marked `STOPPED` (no `Recover` needed; subsequent `Restart` warns about full tasklet replay). Configure the timeout shorter than platform grace periods (Docker defaults to 10 s unless `stop_grace_period` is set; Kubernetes defaults to 30 s).

## Node cleanup

`NodeCleanup` prunes rows no longer referenced anywhere without touching Spring Batch tables or `BATCHHARBOR_AUDIT`:

- Deletes `BATCHHARBOR_EXECUTION_NODE` rows whose `JOB_EXECUTION_ID` no longer exists in `BATCH_JOB_EXECUTION` after `batchharbor.cleanup.retention` (default `30d`, disable with `batchharbor.cleanup.enabled=false`).
- Deletes expired `BATCHHARBOR_NODE` rows that have no remaining `BATCHHARBOR_EXECUTION_NODE` links and no active `BATCHHARBOR_AUDIT` lock (`ACTIVE_EXECUTION_ID IS NOT NULL`), re-checking both `NOT EXISTS` predicates inside the `DELETE` transaction.
- Reads candidate IDs in batches of 1,000 before deleting by primary key to avoid MySQL subquery table locks on `BATCH_JOB_EXECUTION`.
- Runs 10 minutes after startup and once every 24 hours so short-lived worker pods skip cleanup.

## Limitations

- Jobs stopped during deployment do not auto-resume; an operator or scheduler restarts them.
- A job launched at the exact instant the last active job finishes stopping can miss the shutdown loop.
- `BATCHHARBOR_AUDIT` is never pruned automatically.
