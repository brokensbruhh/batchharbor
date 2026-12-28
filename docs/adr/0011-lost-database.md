# ADR 0011. When the database goes away

Date: 2026-12-29. Status: Accepted.

BatchHarbor writes to the database from several places: the heartbeat, the node and the end of a job, the lock and the result of an action. This is what happens in each of them if the connection breaks.

## Nodes after an outage

When the database is back, the last heartbeat of every node is older than `stale-after`. Until the nodes write again, every running job looked `STUCK`, and `RECOVER` was allowed without a confirmation. This lasted up to `heartbeat.interval`, or longer if a connection pool was still reconnecting. A job that does not need the database for a while, for example because it sends files, survives such an outage, so it could be started twice.

`NodeHeartbeat` remembers when its own heartbeats failed and adds that time to `stale-after` (`allowedSilence()`). The extra time is dropped once the database has worked for `stale-after`. The state of the runs, the actions, the metrics and the health check use the same number.

- A node that had been silent for `stale-after` before the outage stays dead.
- A node that dies during the outage is noticed up to `stale-after` later.
- If the database fails again and again, only the failures are added up. A dead node is still noticed after `stale-after` of working time in total.
- Waiting for a busy connection pool is not an outage as long as the heartbeat gets through a direct connection (see [ADR 0005](0005-actions.md)). Jobs may keep the pool busy for hours, and dead nodes have to be noticed all the same.
- A console that has never written a heartbeat, for example because its database user may only read, judges by `stale-after` alone.
- A console that starts right after the outage does not know about it. Waiting for `stale-after` after every start was rejected: when the only node crashes and starts again, its old job would look `RUNNING` for one more minute.

`NodesAfterAnOutageTests` cuts a console and a worker off the database and lets the console come back first.

## The lock and the result of an action

If the connection breaks during the commit of the lock, the lock may be saved, but the action fails. Such a lock was never released, and any other action was rejected with "Another action is in progress" until the node was restarted.

`AuditRepository.begin` returns the id of the new row even if the commit has failed. `ActionService` deletes this row and keeps trying until the database is back. It does not delete by the `Idempotency-Key`: the user may have clicked again, and the row with this key may belong to the second request.

The result of an action is recorded in the thread of the request, and the user waits for it. Ten attempts took more than five minutes, because without the database each of them waits for the connection pool, 30 seconds by default. Now there is no new attempt after 2 seconds, and the rest is done in the background.
