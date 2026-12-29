# ADR 0008. Execution detail page and operator actions

Date: 2026-12-22. Status: Accepted.

## Decisions

- Button availability, denial reasons, and risk warnings come from `allowedActions` on `GET /api/executions/{id}`. The UI only controls layout order (one primary action button; `Abandon` is always kept in the secondary menu).
- Risky actions require typing the exact job name. If a new risk appears while the dialog is open, the server returns `409 confirmation-required`, the dialog displays the new warning, and previously typed input is cleared.
- An `Idempotency-Key` is generated when the dialog opens. On unclear failures (network drop, `5xx`, `408`, `429`), retrying sends the same key so the action can't run twice. On other `4xx` errors, the UI generates a new key.
- Internal consoles often run over plain HTTP where `crypto.randomUUID()` and the Clipboard API are unavailable. Keys use `crypto.getRandomValues()`, and the copy button shows a message when clipboard access is blocked.
- Spring Batch does not create step rows for steps skipped on restart. BatchHarbor looks up prior completed attempts (`doneEarlier`) and renders `"Not repeated, done in run <id>"`, matching Spring Batch's last-execution semantics per step name.
- Steps named `step:partition` collapse into a single expandable row, sorting failed/stuck partitions ahead of completed ones and showing the failed partition name in the error header. The row opens 500 partitions at a time. With 20,000 at once it took 18 seconds, and the page was frozen after that.
- While a run detail page is open on an active job, the page polls `GET /api/executions/{id}` every 2 seconds rather than broadcasting step counters over the shared SSE feed. With more than 2,000 steps the pause is one millisecond per step, up to 30 seconds, because 20,000 of them are 5 MB.
- Because Spring Batch overwrites `END_TIME` with the timestamp of `abandon`/`recover`, BatchHarbor prefers `FINISHED_AT` or the dead node's last heartbeat timestamp when computing execution duration. The same goes for the steps that `recover` has marked as failed, their exit code is still `EXECUTING`. Other steps have ended on their own, and their `END_TIME` is right.
- Before a stopped or failed job is restarted, BatchHarbor has to know which steps saved no position. Only Spring Batch can read that, and it loads every step with its own query. So the question is asked only when a restart is possible at all, and only about one partition of each unfinished step. On PostgreSQL a stopped run with 1,000 partitions went from 115 to 14 ms.
- The page lists the last 50 attempts and shows the total. A scheduler that restarts a broken job every minute makes thousands of them. With 5,000 attempts the queries went from 48 to 7 ms.

## Limitations

- The restart dialog notes that completed steps are *normally* skipped (steps configured with `allowStartIfComplete=true` still re-run, which is not exposed in metadata tables).
- No percentage progress estimate; exact read/write/skip/rollback counters are displayed instead.
- Operator audit reasons are masked via `SecretMasker`, but credentials should still never be entered into audit comments.
