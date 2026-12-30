# ADR 0011. When the database goes away

Date: 2026-12-29. Status: Accepted.

BatchHarbor writes to the database from several places: the heartbeat, the node and the end of a job, the lock and the result of an action. This is what happens in each of them if the connection breaks.

## Nodes after an outage

When the database is back, the last heartbeat of every node is older than `stale-after`. Until the nodes write again, every running job looked `STUCK`, and `RECOVER` was allowed without a confirmation. This lasted up to `heartbeat.interval`, or longer if a connection pool was still reconnecting. A job that does not need the database for a while, for example because it sends files, survives such an outage, so it could be started twice.

`NodeHeartbeat` remembers when its own heartbeats failed and adds that time to `stale-after` (`allowedSilence()`). The extra time is dropped once the database has worked for `stale-after`. The state of the runs, the actions, the metrics and the health check use the same number.

- An outage begins as soon as the pool fails. The heartbeat tries a direct connection after that, and without the database this may take 30 seconds more. If it was counted only in the end, the live nodes looked dead for a few seconds after an outage of about a minute.
- A node that had been silent for `stale-after` before the outage stays dead.
- A node that dies during the outage is noticed up to `stale-after` later.
- If the database fails again and again, only the failures are added up. A dead node is still noticed after `stale-after` of working time in total.
- Waiting for a busy connection pool is not an outage as long as the heartbeat gets through a direct connection (see [ADR 0005](0005-actions.md)). Jobs may keep the pool busy for hours, and dead nodes have to be noticed all the same.
- If a heartbeat was late for another reason, for example because of a long GC pause, the log says that other nodes could consider this one dead.
- A console that has never written a heartbeat, for example because its database user may only read, judges by `stale-after` alone.
- A console that starts right after the outage does not know about it. Waiting for `stale-after` after every start was rejected: when the only node crashes and starts again, its old job would look `RUNNING` for one more minute.

`NodesAfterAnOutageTests` cuts a console and a worker off the database and lets the console come back first.

## The lock and the result of an action

If the connection breaks during the commit of the lock, the lock may be saved, but the action fails. Such a lock was never released, and any other action was rejected with "Another action is in progress" until the node was restarted.

`AuditRepository.begin` returns the id of the new row even if the commit has failed. `ActionService` deletes this row and keeps trying until the database is back. It does not delete by the `Idempotency-Key`: the user may have clicked again, and the row with this key may belong to the second request.

The result of an action is recorded in the thread of the request, and the user waits for it. Ten attempts took more than five minutes, because without the database each of them waits for the connection pool, 30 seconds by default. Now there is no new attempt after 2 seconds, and the rest is done in the background.

## A database that stops answering

If the server disappears without closing its connections, for example during a failover, the thread that waits for an answer waits forever: the drivers have no limit by default. The pool replaces only idle connections. This stopped the heartbeat for good, so a healthy node looked dead until its restart. The live feed, the audit log and the health check could hang in the same way.

Now every query of BatchHarbor has two limits:

1. After 10 seconds the driver asks the server to cancel the query. For the heartbeat it is a sixth of `stale-after` if that is less.
2. After 15 seconds, or one and a half of the first limit, the connection is closed (`Connection.setNetworkTimeout`).

If the server does not answer at all, it takes longer. The driver waits for its own cancel request too, up to 10 seconds on PostgreSQL (`cancelSignalTimeout`) and up to 30 on MySQL. With TLS, Java waits for the server once more when it closes the connection. A query was given up after 20 seconds on PostgreSQL, 30 on PostgreSQL with TLS and 40 on MySQL.

The order is important. If the connection is closed first, the query stays on the server, for example waiting for a lock, and each heartbeat adds another one.

When a connection breaks, the heartbeat is sent at once over a direct one, as if the pool was busy (see [ADR 0005](0005-actions.md)). Waiting for the next `interval` and then for the pool could take longer than `stale-after`.

The default settings leave enough time for all this: 10 seconds of `interval` and 40 of waiting are less than the 60 of `stale-after`. When PostgreSQL 17 and MySQL 8.4 were killed in the middle of the heartbeats and started again at another address, the live nodes were silent for up to 40 seconds.

Before the connection returns to the pool, it gets its former timeout back, so that a long query of a job does not break. HikariCP resets it too, but other pools may not. They may also wait forever when they check a connection, because the limit is set after the pool has given it out. Spring Batch takes its connections from the pool directly, so its queries have no limit at all. `socketTimeout` in the JDBC URL helps in both cases.

`VanishedDatabaseTests` puts a network between the pool and PostgreSQL that loses its connections in the middle of a heartbeat.
