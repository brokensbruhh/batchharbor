# ADR 0002. Recording root failure causes

Date: 2026-12-22. Status: Accepted.

## Problem

Spring Batch truncates `EXIT_MESSAGE` to the first 2,500 characters of the stack trace. When a chunk fails, those 2,500 characters get filled up by the outer `FatalStepExecutionException: Unable to process chunk` wrapper, cutting off the actual root cause. In the demo, `"has no IBAN"` did not appear in either `BATCH_JOB_EXECUTION` or `BATCH_STEP_EXECUTION`. A console reading only `BATCH_*` tables cannot explain why the job failed.

## Decision

`NodeTrackingListener.afterJob` extracts the root causes from `JobExecution.getAllFailureExceptions()`, masks sensitive parameter values and credential patterns via `SecretMasker`, truncates to 2,000 characters, and stores the result in `BATCHHARBOR_EXECUTION_NODE.FAILURE_CAUSE`.

## Consequences

- Root failure causes are available only for executions run with BatchHarbor attached. Older runs fall back to `EXIT_MESSAGE`.
- After a hard JVM crash, `afterJob` does not run, so `FAILURE_CAUSE` remains null.
- NUL characters are removed. If the database still rejects the text, `FAILURE_CAUSE` remains null and only `FINISHED_AT` is recorded.
- Exception messages can still contain sensitive data not matched by `SecretMasker`; masking runs both before saving to the DB and when building API responses.
