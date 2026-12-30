# Changelog

## [Unreleased]

## [0.3.2] - 2026-12-30

Nothing to do when updating from 0.3.1: the tables and the settings are the same.

### Changed
- The JARs contain the license: `META-INF/LICENSE.txt`.
- The JARs have stable names for the Java module system: `io.github.brokensbruhh.batchharbor.core`, `.starter` and `.ui`. The names used to come from the file names.

### Deprecated
- Spring Boot 4.0. Its free updates end on December 31, 2026. BatchHarbor 0.3.x still runs on it, 0.4.0 will need 4.1 or newer.

### Security
- An action is accepted only if the `Sec-Fetch-Site` header is missing or says that the request comes from the same origin. Only the exact values `cross-site` and `same-site` used to be rejected.
- `GET /api/session` gives the CSRF token only to users who can act. If the application lets everybody open the console, every such request without a cookie used to create an HTTP session.
- Before signing in, the console no longer tells the names of its roles.
- Masking hides a password in a URL if it is longer than 200 characters, like the temporary passwords of Amazon RDS, or starts with digits and a comma, like `1234,secret`.

### Fixed
- On MySQL the filter by a frequent job no longer reads and sorts all its executions. With 1,000,000 executions in the database it took 3.6 s, now 3 ms.
- On PostgreSQL the filter by a rare or unknown job no longer reads the whole history: 370 ms -> 3 ms on the same amount of data, or 40 ms without the optional indexes.
- If the list of jobs cannot be read in 10 seconds, the page shows the jobs of the newest executions and tries again in 5 minutes. It used to show an error and to repeat the same scan at once.
- The daily cleanup of old records searches the table once. It used to start from the beginning for every 1,000 deleted rows: 79 s -> 3 s for 200,000 rows on MySQL.
- A browser that stops reading, for example on a laptop that went to sleep, no longer delays the shutdown of the application: 38 s -> 1 s. After 10 seconds it is disconnected, and 32 such browsers no longer stop the updates for the others.
- If the database server disappears without closing its connections, the queries of BatchHarbor end with every connection pool. It used to work only with HikariCP.
- If the result of an action cannot be saved, BatchHarbor tries less and less often, from every 2 seconds to once a minute. After a minute the log explains why the execution is still locked. This was visible only at the `DEBUG` level.
- After an outage of about a minute the live nodes no longer look dead for a few seconds. The heartbeat counted the outage only after it had tried both the pool and a direct connection.
- The log warns if a heartbeat was so late that other nodes could consider this one dead.
- The health check reads the database at most once every 2 seconds. Every request to `/actuator/health` used to count the stuck executions again.
- If the stuck executions cannot be counted, the metric `batchharbor.nodes.alive` keeps its value. It used to become `NaN` too.
- Masking no longer hides the address in `http://[2001:db8::1]:8080/a@b` and ordinary words in errors like `Basic authentication failed`.
- The page of a run with more than 100,000 partitions opens. The browser used to run out of stack, and the page stayed empty.
- A step that a flow runs twice is two rows in the table of steps, even if its name has a colon. It used to look like two partitions. If a step is called like its partitions, their rows are no longer mixed up when the page is updated.
- The error of a run names every step with an error of its own. If a partition had failed too, the other steps were left out.
- While the server does not answer, an open page asks it less and less often: after 5, 10, 20, 40 and then 60 seconds. It used to ask every 5 seconds.
- After the dialog of an action is closed, the page no longer asks for its result. A screen reader announces a new warning in the dialog.
- After the last click on `Show more` the keyboard focus goes to the first new partition. It used to be lost together with the button.
- On a phone the table of steps has no gap in place of an unknown duration.

## [0.3.1] - 2026-12-30

Nothing to do when updating from 0.3.0: the tables and the settings are the same.

### Security
- If one line of an error has both `Authorization` and `Proxy-Authorization`, masking hides both keys. The second one could stay visible.

### Fixed
- When all connections of the pool are in use, the heartbeat opens one connection of its own. It used to open two in a row, and the second one had to be ready within the pool's `connection-timeout`. With a short timeout and a slow connection a live node could look dead, and the console offered to recover its job.
- HikariCP no longer warns about `idleTimeout` at every such heartbeat.
- An error no longer loses the word after a hidden `Authorization` header. The console showed `Authorization: Token abc rejected` as `Authorization: ******`, without `rejected`.
- After Recover the steps that ended before the crash keep their time. It could become shorter or turn into `0 ms`, because it was cut at the last heartbeat of the node.
- After Recover the step that was running at the moment of the crash no longer shows `0 ms` if nobody knows how long it worked.

## [0.3.0] - 2026-12-29

### Upgrading from 0.2.3
- With the default prefix `BATCH_` there is nothing to do. The tables are the same, and nodes with 0.2.3 and 0.3.0 can run side by side during the update.
- If your Spring Batch tables have another prefix or schema, the BatchHarbor tables get it too, for example `ORDERS_BATCHHARBOR_NODE` or `BILLING.BATCHHARBOR_NODE`. To keep the old ones, set `batchharbor.schema.table-prefix=BATCHHARBOR_` before the update. If several applications used them together, only one should keep them.
- If your application declares its own beans of `NodeRepository`, `NodeHeartbeat`, `ExecutionQueryRepository`, `AuditRepository`, `ActionService` or some other classes of BatchHarbor, their constructors have new parameters.

### Added
- After an ordinary failure the restart dialog names the tasklet steps that will start again from the beginning. For a partitioned step it also tells how many partitions.
- Every page says at the bottom which time zone its times are in. Runs older than half a year show the year.
- `batchharbor.schema.table-prefix` sets the prefix of the BatchHarbor tables.

### Changed
- The `BATCHHARBOR_*` tables have the schema and the prefix of the Spring Batch tables, so two applications in one database no longer mix up their executions.

### Security
- If the application has CSRF protection off and CORS open for every site, a page of another site can no longer control jobs on behalf of an operator. This works over HTTPS.
- Masking also hides signatures of temporary links to files in Azure, Amazon S3 and Google Cloud, keys in Azure connection strings, passwords in Oracle URLs, and the rest of a password after a quote or an at sign in it.
- Masking hides the whole `Authorization` header. With a scheme like `Token` or `ApiKey` it hid only the name of the scheme and left the key itself.

### Fixed
- Restart asks for confirmation if the node died in the middle of a tasklet. After Recover it used to repeat all the work without a warning.
- Restart no longer warns about abandoned steps, because Spring Batch does not repeat them.
- The page of a run with thousands of partitions no longer freezes. It shows 500 partitions at a time, the failed ones first.
- One execution with a status that Spring Batch does not have, for example a typo after a manual fix with SQL, no longer breaks every page of the console. It is shown as `Unknown`.
- While the database does not answer, an open console adds one line per request to the log, not a stack trace of more than 80 lines. The API answers 503 instead of 500.
- BatchHarbor stays off if Spring Batch keeps jobs in memory or in MongoDB, and the log says how to change that. The console used to open and show nothing but errors.
- After a database outage longer than `heartbeat.stale-after`, live nodes looked dead until their next heartbeat. For several seconds their jobs were `STUCK`, and Recover was allowed although the jobs still worked. Now the time of the outage does not count.
- If the connection breaks at the moment when an action locks the execution, the execution no longer stays locked until the node is restarted.
- An action no longer waits for several minutes if the database goes away in the middle of it. The result is recorded when the database is back.
- If the database server disappeared without closing its connections, for example during a failover, the heartbeat waited for an answer forever, and the node looked dead until it was restarted. Now it gives up and opens another connection. This works with HikariCP.
- `Show earlier` and `Back to newest` open the list at its top. `Back to newest` used to leave you at the end of the page.
- The console keeps the place of a person who works with a keyboard or a screen reader: after opening another page, turning a page of a list and closing a dialog opened from the menu. A screen reader also tells the new state of an open run and a new warning in a dialog.
- On a phone the menu with actions fits the screen, and a long parameter value takes the whole width.
- In Safari before 27 any click at the top of the start page opened the last run of the list. On a wide screen only the name of a job is a link now. You can also select the text of a row and see the full start time on hover.
- The list of steps shows `0 ms` for a step that took no time. On a phone it no longer has a label `Took` with nothing after it.
- If a class of the application extends `JdbcDefaultBatchConfiguration`, BatchHarbor takes the database and the table prefix from it. Without that it read the `BATCH_*` tables, or did not start with two `DataSource` beans.
- If the `BATCHHARBOR_*` tables do not exist, the log says so and tells how to create them. It used to show only the SQL that had failed.

## [0.2.3] - 2026-12-27

### Fixed
- Without the `BATCHHARBOR_*` tables, or without rights to them, 0.2.2 kept every finished job in memory and wrote a warning about each one every `heartbeat.interval`. Now such a job gets one warning when it starts and one when it ends.
- If there is no free database connection when a job starts, its node is recorded a little later. Before, such a job stayed `RUNNING` after its node died, and its end and failure cause were lost.
- The health check no longer waits until the connection pool gives up. When all connections are in use, it answers in half a second with the last known numbers and stays `UP` as long as the heartbeat gets through.
- Metrics show the last known values for a whole minute, as documented, even if the connection pool gives up earlier.
- `batchharbor.schema.initialize=true` creates the tables even if the application has its own `NodeRepository` bean.

## [0.2.2] - 2026-12-26

### Fixed
- The heartbeat no longer stops for good after a JVM error such as `OutOfMemoryError`.
- A node with all its database connections in use no longer looks dead. If the HikariCP pool gives no connection, the heartbeat opens its own for one update.
- The end of a job is recorded even if the database cannot store the text of its error.
- The end of a job is recorded after all `afterJob` listeners of the application. Until then a restart asks for confirmation.
- The node and the failure cause are recorded when another `beforeJob` listener throws an exception.
- A job that ended while the database was unavailable no longer stays `RUNNING` until its node is restarted. It becomes `STUCK` after `heartbeat.stale-after`, and Recover is allowed. The same applies if the database rejects the error text, for example a NUL character on PostgreSQL.
- Restart warns again that a partitioned tasklet repeats its work if the partitioned step and its partitions have the same name. This was broken in 0.2.1. Steps with a colon in the name are no longer taken for partitions of one step.
- Recover asks for confirmation if steps were saved after the node died. With remote partitioning the workers may still be busy.
- An execution whose id was used before, for example after the `BATCH_*` tables were created anew, no longer belongs to the old node.
- Restart works again after the application context is stopped and started.
- If the database fails while the result of an action is being recorded, the node keeps trying. Before, the execution stayed locked until that node was restarted.
- `management.health.batchharbor.enabled=false` and `management.health.defaults.enabled=false` turn the health check off.
- BatchHarbor uses the database and the table prefix from `@EnableJdbcJobRepository`. Before, the application did not start with two `DataSource` beans, or the console read the wrong tables. If it is still not clear which database to use, the error lists the beans and asks for `@BatchDataSource`.
- Metrics no longer wait up to 30 seconds for a database connection. After a second they return the last known values, and after a minute without an answer `NaN`.
- More secrets are masked: JWT without `Bearer`, `Authorization` and `Cookie` headers, passwords with a slash in URLs, and parameters with `authorization`, `cookie`, `jwt` or `passphrase` in the name.
- Restart of a job that injects `JobOperator` without `@Lazy` is rejected with an explanation. Spring Batch does not know such a job, and the action failed with `IllegalArgumentException`.
- The API answers 400 instead of 500 to a NUL character in the job name or the reason, and to dates that the database does not store.

## [0.2.1] - 2026-12-25

### Added
- Spring Boot 4.0 and 4.1 are supported and tested. Version 0.2.0 works on them too.
- The IDE now suggests `batchharbor.*` settings and explains them.

### Changed
- Metrics and the health check no longer count a whole day of history to find stuck jobs.
- In the health details the last heartbeat error is now called `heartbeatError`. Before, it could hide the message that the heartbeat is stale.
- The page of a stopped job with many partitions opens faster. BatchHarbor used to load all of them just to find out if a restart is risky.
- The run page lists the last 50 attempts. The total is still shown.

### Fixed
- Live updates did not come back if the feed was stopped and started again.

## [0.2.0] - 2026-12-23

### Upgrading from 0.1.0
- If you create the tables with Flyway or Liquibase, or use MySQL, add the new index on `BATCHHARBOR_AUDIT` yourself. With `batchharbor.schema.initialize=true` PostgreSQL gets it at startup. `CONCURRENTLY` does not work inside a transaction, so in Liquibase set `runInTransaction="false"`.

  ```sql
  -- PostgreSQL
  CREATE INDEX CONCURRENTLY IF NOT EXISTS BATCHHARBOR_IX_AUDIT_NODE ON BATCHHARBOR_AUDIT (NODE_ID) WHERE ACTIVE_EXECUTION_ID IS NOT NULL;
  -- MySQL
  CREATE INDEX BATCHHARBOR_IX_AUDIT_NODE ON BATCHHARBOR_AUDIT (NODE_ID, ACTIVE_EXECUTION_ID);
  ```

- If you ran the optional `docs/sql/indexes-postgresql.sql`, drop one index and run the script again. The index has new columns under the same name.

  ```sql
  DROP INDEX CONCURRENTLY IF EXISTS BATCHHARBOR_IX_EXECUTION_INSTANCE;
  ```

### Added
- Optional Micrometer meters `batchharbor.executions.stuck`, `batchharbor.nodes.alive`, `batchharbor.live.streams`, `batchharbor.actions` and `batchharbor.actions.duration`.
- Optional Spring Boot health contributor `batchHarbor`.
- CI checks: ESLint, SpotBugs, JaCoCo reports and release packaging.

### Changed
- The live dashboard reads only recent executions between full reads every 5 minutes.
- Metadata queries time out after 10 seconds.
- Each node serves at most 200 open dashboard streams with 32 sender threads.
- The run page reloads only when its own job changes.
- New optional PostgreSQL indexes in `docs/sql/indexes-postgresql.sql`: `(JOB_INSTANCE_ID, JOB_EXECUTION_ID)` and `(JOB_INSTANCE_ID, JOB_NAME)`.

### Security
- Failure causes and audit reasons are now masked before saving to the database.

### Fixed
- A repeated click with the same `Idempotency-Key` could be rejected if the first one finished in between. It now returns the first result.
- Handle CRLF (`\r\n`) line endings properly in the frontend SSE parser.
- Pull in `mariaDB4j-db-winx64` only on Windows builds.
- Add the `BATCHHARBOR_IX_AUDIT_NODE` index on `BATCHHARBOR_AUDIT` so node cleanup does not scan the table.

### Documentation
- Screenshots in `README.md`, architecture notes (`docs/adr/0001`-`0009`), `CONTRIBUTING.md`, and `SECURITY.md`.

## [0.1.0] - 2026-12-22

Initial release:

- `batchharbor-core`: read-only metadata queries for PostgreSQL and MySQL, node heartbeats and stuck-job detection, server-side `ActionPolicy`, DB-locked actions (`STOP`, `RESTART`, `RECOVER`, `ABANDON`), graceful shutdown, cleanup, and secret masking.
- `batchharbor-spring-boot-starter`: Spring Boot 4.2 / Spring Batch 6.1 auto-configuration for web and headless worker nodes, `@BatchDataSource` support, isolated REST + SSE endpoints, and role checks (`BATCHHARBOR_VIEWER` / `BATCHHARBOR_OPERATOR`).
- `batchharbor-ui`: embedded React console with the timeline tape, needs-attention filter, run details (with collapsed partitions and earlier attempts), confirmation dialogs, and audit log.
- `batchharbor-demo`: demo app with five incident scenarios, Docker Compose setups for PostgreSQL and MySQL, two-JVM integration tests, Playwright E2E tests, and 100k-run benchmarks.

[Unreleased]: https://github.com/brokensbruhh/batchharbor/compare/v0.3.2...HEAD
[0.3.2]: https://github.com/brokensbruhh/batchharbor/compare/v0.3.1...v0.3.2
[0.3.1]: https://github.com/brokensbruhh/batchharbor/compare/v0.3.0...v0.3.1
[0.3.0]: https://github.com/brokensbruhh/batchharbor/compare/v0.2.3...v0.3.0
[0.2.3]: https://github.com/brokensbruhh/batchharbor/compare/v0.2.2...v0.2.3
[0.2.2]: https://github.com/brokensbruhh/batchharbor/compare/v0.2.1...v0.2.2
[0.2.1]: https://github.com/brokensbruhh/batchharbor/compare/v0.2.0...v0.2.1
[0.2.0]: https://github.com/brokensbruhh/batchharbor/compare/v0.1.0...v0.2.0
[0.1.0]: https://github.com/brokensbruhh/batchharbor/releases/tag/v0.1.0
