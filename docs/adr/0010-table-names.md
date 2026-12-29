# ADR 0010. Names of the BatchHarbor tables

Date: 2026-12-28. Status: Accepted.

Ids of job executions are unique only within one set of Spring Batch tables. Two applications with the prefixes `ORDERS_BATCH_` and `BILLING.BATCH_` both have an execution 1. In 0.2 they shared one row of `BATCHHARBOR_EXECUTION_NODE`, so the console showed the node and the error of the other application. In the worst case the node of the other application is dead, a running job looks `STUCK`, and Recover is allowed.

- The BatchHarbor tables get the schema and the prefix of the Spring Batch tables: `ORDERS_BATCH_` gives `ORDERS_BATCHHARBOR_NODE`, `BILLING.BATCH_` gives `BILLING.BATCHHARBOR_NODE`. With the default prefix the names stay the same.
- `batchharbor.schema.table-prefix` sets another prefix. It is needed if the application may not use the schema of Spring Batch for other tables, or to keep the tables of 0.2.
- If the application creates new tables and there are old ones, the log says how to keep them. BatchHarbor does not take them by itself, because another application may be using them.
- The prefix without the schema has 45 characters at most. Then the longest name, the one of an index, has 63. PostgreSQL cuts longer names, and MySQL rejects those over 64.
- The alternative was a column with the prefix. It would become a part of the primary key, so everybody would have to migrate the tables, and nodes with 0.2 would fail as soon as the first node with the new version starts. Now only applications with another prefix have something to do.
- The prefixes `X_` and `X_BATCH_` give the same names. If both are in one schema, one of the applications has to set `batchharbor.schema.table-prefix`.

`TwoApplicationsInOneDatabaseTests` runs two applications side by side. The tests of queries and cleanup use tables in a separate schema, on PostgreSQL and MySQL.
