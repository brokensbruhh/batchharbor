# BatchHarbor

Web console for Spring Batch: inspect failed steps, detect stuck runs, and restart jobs safely.

[![CI](https://github.com/brokensbruhh/batchharbor/actions/workflows/ci.yml/badge.svg)](https://github.com/brokensbruhh/batchharbor/actions/workflows/ci.yml)
[![Maven Central](https://img.shields.io/maven-central/v/io.github.brokensbruhh/batchharbor-spring-boot-starter)](https://central.sonatype.com/artifact/io.github.brokensbruhh/batchharbor-spring-boot-starter)
[![License](https://img.shields.io/badge/license-Apache--2.0-blue)](LICENSE.txt)

[По-русски](README.ru.md)

![Recovering and restarting a job after its node crashed](docs/images/incident.gif)

A Spring Boot starter for debugging and recovering Spring Batch jobs without running SQL against `BATCH_*` tables by hand.

When a JVM crashes mid-job, Spring Batch leaves the execution in `STARTED` indefinitely and refuses to restart it. BatchHarbor tracks node heartbeats, flags executions whose owning JVM stopped reporting as `STUCK`, and lets an operator recover and resume the job from its last committed chunk.

## Quick start (demo)

Requires Docker.

```shell
git clone https://github.com/brokensbruhh/batchharbor.git
cd batchharbor
docker compose up --build
```

Open <http://localhost:8080> and sign in with `operator` / `operator` (or `viewer` / `viewer` for read-only access). The demo seeds completed, failed, running, stopped, and crashed-node executions. The crashed worker's job transitions to `STUCK` after 60 seconds without a heartbeat.

Without Docker (uses embedded PostgreSQL on port `15432`, JDK 17+ required):

```shell
./mvnw spring-boot:test-run -pl batchharbor-demo -am
# Windows PowerShell:
.\mvnw.cmd spring-boot:test-run -pl batchharbor-demo -am
```

## Screenshots

| Failure breakdown & expanded partitions | Action audit log | Mobile view (375px) |
|---|---|---|
| ![Failed partitioned step details](docs/images/run-partitions.png) | ![Action audit log](docs/images/audit-log.png) | ![Mobile console layout](docs/images/mobile.png) |

## Installation

Requires Java 17+, Spring Boot 4.0-4.2 (Spring MVC), and PostgreSQL or MySQL. With any other database the application does not start. If your tests use H2, set `batchharbor.enabled=false` for them.

Spring Boot 4.0 gets no free updates after December 31, 2026. BatchHarbor 0.3.x still runs on it, 0.4.0 will need 4.1 or newer.

Add the starter from Maven Central:

```xml
<dependency>
  <groupId>io.github.brokensbruhh</groupId>
  <artifactId>batchharbor-spring-boot-starter</artifactId>
  <version>0.3.1</version>
</dependency>
```

With Gradle:

```kotlin
implementation("io.github.brokensbruhh:batchharbor-spring-boot-starter:0.3.1")
```

Enable table creation (for dev/local setups):

```yaml
batchharbor:
  schema:
    initialize: true   # creates BATCHHARBOR_NODE, BATCHHARBOR_EXECUTION_NODE, BATCHHARBOR_AUDIT
```

Start the app and open `/batchharbor`. The UI is read-only by default. To enable `stop`, `restart`, `recover`, and `abandon`:

```yaml
batchharbor:
  actions:
    enabled: true      # requires Spring Security
```

| Role | Permissions |
|---|---|
| `BATCHHARBOR_VIEWER` | Read-only access when Spring Security is present |
| `BATCHHARBOR_OPERATOR` | Read access + stop, restart, recover, abandon |

The authority in Spring Security needs the usual prefix: `ROLE_BATCHHARBOR_OPERATOR`. `hasRole` and `roles(...)` add it, but roles from a JWT often come without it, or with `SCOPE_`. A `RoleHierarchy` is not taken into account.

To try the actions on your computer, give the role to the default user of Spring Boot:

```yaml
spring:
  security:
    user:
      name: admin
      password: admin
      roles: BATCHHARBOR_OPERATOR
```

For Flyway/Liquibase migrations, use the DDL scripts for [PostgreSQL](batchharbor-core/src/main/resources/io/github/brokensbruhh/batchharbor/schema-postgresql.sql) or [MySQL](batchharbor-core/src/main/resources/io/github/brokensbruhh/batchharbor/schema-mysql.sql). On large histories, apply the optional indexes in [docs/sql](docs/sql).

Headless worker nodes (without Spring MVC) should also include the starter so they emit heartbeats and record node ownership.

## What it does

- Detects stuck jobs via per-node heartbeats: executions owned by silent nodes show up as `STUCK` instead of `RUNNING`. So do jobs that ended while Spring Batch could not save that.
- Puts the failure context on one screen: root cause, failed step (including collapsed partitions), read/write/skip counters, job parameters, and previous attempts.
- Validates `stop`, `restart`, `recover`, and `abandon` server-side in `ActionPolicy`, warns on non-idempotent risks (such as restarting an interrupted tasklet), and guards against double clicks with a DB unique lock + `Idempotency-Key`.
- Logs every operator action with username, timestamp, optional reason, and outcome.
- Optionally stops running jobs before the datasource closes (`batchharbor.shutdown.stop-jobs=true`) so deploys don't leave runs stuck in `STARTED`.

With 100,000 executions and 1,000,000 steps in the database (with the optional indexes), the list and run views render in ~35-45 ms ([benchmarks](docs/adr/0003-reading-metadata.md)).

## Architecture

```mermaid
flowchart LR
  browser[Browser] -->|REST + SSE| console
  subgraph app[Host application]
    console[BatchHarbor] -->|stop, restart, recover, abandon| operator[Spring Batch JobOperator]
  end
  worker[Worker nodes with starter] -->|heartbeat| tables
  console -->|read-only SQL| meta[(BATCH_* tables)]
  console -->|audit, locks, heartbeats| tables[(BATCHHARBOR_* tables)]
  operator --> meta
```

BatchHarbor never writes to `BATCH_*` tables directly. All state transitions go through Spring Batch's `JobOperator`.

Design notes, benchmarks, and test findings live in [docs/adr](docs/adr). A few Spring Batch 6.x edge cases covered by tests:

- `JobOperator.recover` does not check whether the job is still running and can break an active execution.
- Concurrent `restart` calls for the same execution can launch duplicate runs.
- `JobOperator.stop` can cause `OptimisticLockingFailureException` against an active chunk step writing to the same row.

## Alternatives

| | BatchHarbor | [Seldon](https://github.com/ibrahimbayramli/seldon) | [spring-batch-dashboard](https://github.com/making/spring-batch-dashboard) | Micrometer + Grafana |
|---|---|---|---|---|
| Focus | Incident debugging & recovery | Scheduling (`@Scheduled`, Quartz, Batch) | Read-only history viewer | Metrics, alerting, trends |
| Deployment | Embedded starter | Embedded starter | Standalone app | External stack |
| Launch job / pause schedule | No | Yes | No | No |
| Restart, stop, recover | Yes | - | No (read-only) | No |
| Crashed-node (`STUCK`) detection | Yes | - | - | Via custom alert rules |

BatchHarbor isn't a scheduler or a metrics stack. Pair it with Micrometer + Prometheus/Grafana for alerting and long-term trends. If you need schedule management, look at Seldon; if you only want a standalone read-only viewer without adding a dependency to your app, look at `spring-batch-dashboard`. (Spring Cloud Data Flow is no longer maintained as open source.)

## Monitoring

With Micrometer on the classpath, the starter registers these meters:

| Meter | Type | Description |
|---|---|---|
| `batchharbor.executions.stuck` | gauge | Unfinished executions whose node stopped sending heartbeats or whose end was not saved, regardless of age |
| `batchharbor.nodes.alive` | gauge | Nodes with a fresh heartbeat |
| `batchharbor.live.streams` | gauge | Open dashboard streams on this node |
| `batchharbor.actions` | counter | Operator actions, tagged with `type` and `outcome` |
| `batchharbor.actions.duration` | timer | Duration of operator actions, with the same tags |

The first two gauges are read from the shared database, so every node reports the same value. If the database does not answer within a second, they show the last known values for up to a minute, then `NaN`. Use `max`, not `sum`, in an alert:

```promql
max(batchharbor_executions_stuck) > 0
```

With Spring Boot Actuator, the `batchHarbor` health contributor reports `DOWN` if this node cannot send its heartbeat or read the database. Stuck executions appear in the details and do not change the status. `management.health.batchharbor.enabled=false` turns it off.

When the pool has no free connection, the check answers in half a second with the last known numbers and stays `UP` while the heartbeat still gets through. Spring Boot's own `db` check waits for a connection.

## Security

- Mutating actions are disabled by default (`batchharbor.actions.enabled=false`) and refuse to activate without Spring Security.
- If the name of a job parameter contains `password`, `secret`, `token`, `key`, `authorization`, `cookie` or a similar word, its value is masked in the parameter list, in error messages and in the stored `FAILURE_CAUSE`. Add your own words with `batchharbor.masking.additional-keys`.
- Other parameter values, error messages and audit reasons are cleaned of passwords in URLs, signatures of temporary links (Azure, Amazon S3, Google Cloud), JWTs, `Authorization` and `Cookie` headers, and pairs like `password=...`. Masking cannot catch everything, so don't put secrets in job parameters or audit reasons.
- Without Spring Security, anyone with network access to the app can view the console.
- All UI assets and fonts are bundled in the JAR with a strict CSP (no external requests).

## Known limitations

- Restart requires the `Job` bean to be present in the same application. If the job injects `JobOperator` itself, that dependency must be `@Lazy`, otherwise Spring Batch does not know the job.
- Restart and Abandon need the classes of all job parameters. Without them the action ends as `FAILED`.
- Standard `Tasklet` steps cannot be interrupted mid-execution; they stop once their method returns. The same applies to a `StoppableTasklet` inside a partition.
- Stop does not reach a job that runs inside a `JobStep`. Stop that job separately.
- The node of a job is not tracked if its bean does not extend `AbstractJob`, for example because of a JDK proxy. There is a warning in the log.
- Spring Batch stores local time without a zone. All nodes must run in the same time zone. If the console runs in another one, set `batchharbor.time-zone`. The page shows times in the time zone of your browser.
- The audit log is not pruned. Delete old rows of `BATCHHARBOR_AUDIT` yourself, but only those where `ACTIVE_EXECUTION_ID` is null.
- A node is considered dead after `batchharbor.heartbeat.stale-after` (default `60s`). If a node stalls longer than that (e.g. long GC pause or network partition) and resumes, recovering and restarting its job can duplicate work.
- If the database server disappears without closing its connections, for example during a failover, BatchHarbor gives up its own queries within 40 seconds. Spring Batch waits forever, and so may a pool other than HikariCP when it checks a connection, unless you set `socketTimeout` in the JDBC URL.
- After a database outage nodes have `heartbeat.stale-after` to report again. A console started right after the outage does not know about it and may show live jobs as `STUCK` until their next heartbeat.
- With remote partitioning or remote chunking, BatchHarbor watches only the node that started the job. If that node dies, the job becomes `STUCK` even while remote workers are still running. Recover asks for confirmation if a step was updated after the node died, but it cannot know about a worker that has saved nothing since then.
- When all pooled connections are in use, the heartbeat waits for the pool and then opens one short-lived connection. This works with HikariCP, and only if `heartbeat.interval` plus the pool's `connection-timeout` is less than `heartbeat.stale-after` (the defaults are 10, 30 and 60 seconds). With other pools, keep a connection free: a `Tasklet` holds one until it returns.
- Does not launch new job instances or manage cron schedules.

## Configuration

| Property (`batchharbor.*`) | Default | Description |
|---|---|---|
| `enabled` | `true` | Enable or disable auto-configuration |
| `path` | `/batchharbor` | Base URL path for the UI and API |
| `viewer-role` | `BATCHHARBOR_VIEWER` | Role required for read access when Spring Security is active |
| `time-zone` | JVM default | Time zone of the JVMs running Spring Batch jobs |
| `schema.initialize` | `false` | Create `BATCHHARBOR_*` tables on startup |
| `schema.table-prefix` | like Spring Batch | Prefix of the `BATCHHARBOR_*` tables |
| `actions.enabled` | `false` | Allow mutating actions (requires Spring Security) |
| `actions.role` | `BATCHHARBOR_OPERATOR` | Role required for mutating actions |
| `actions.pool-size` | `4` | Max concurrent restarted jobs per node |
| `heartbeat.interval` | `10s` | Heartbeat write interval |
| `heartbeat.stale-after` | `60s` | Silence threshold before a node is treated as dead (must match across nodes) |
| `shutdown.stop-jobs` | `false` | Stop host application jobs on graceful shutdown |
| `shutdown.timeout` | `20s` | Max wait for running jobs to save progress on shutdown |
| `cleanup.enabled` | `true` | Periodically prune old nodes and links to deleted executions |
| `cleanup.retention` | `30d` | Retention period after last heartbeat / completion |
| `masking.additional-keys` | `[]` | Extra parameter name substrings to mask |

BatchHarbor keeps its tables in the database of Spring Batch. It takes the `DataSource` and the table prefix from `@EnableJdbcJobRepository` or from your subclass of `JdbcDefaultBatchConfiguration`. If you have neither, it uses the bean with `@BatchDataSource` or the main `DataSource`, and `spring.batch.jdbc.table-prefix`.

Its tables get the same schema and prefix: with `ORDERS.BATCH_` they are `ORDERS.BATCHHARBOR_NODE` and so on. So several applications can share one database, each with its own prefix. If you create the tables with the script, put your prefix there too. Leave the schema out of the index names (`BATCHHARBOR_IX_...`), the database does not accept it there.

Spring Batch 6 keeps jobs in memory if the application has `@EnableBatchProcessing` without `@EnableJdbcJobRepository`, or extends `DefaultBatchConfiguration`. BatchHarbor has nothing to read then, so it stays off and says so in the log. The same goes for MongoDB. To keep jobs in the database, add `@EnableJdbcJobRepository` to the same class, extend `JdbcDefaultBatchConfiguration`, or leave the configuration to Spring Boot.

## Development

Open an issue or PR in [issues](https://github.com/brokensbruhh/batchharbor/issues) (see [CONTRIBUTING.md](CONTRIBUTING.md) and [SECURITY.md](SECURITY.md)). Building and running the full test suite requires JDK 17+ and Docker (for MySQL Testcontainers):

```shell
./mvnw verify
```

Planned next: launching jobs with parameters, duration trends, failure webhooks.

## License

[Apache 2.0](LICENSE.txt). Independent project, not affiliated with the Spring team.
