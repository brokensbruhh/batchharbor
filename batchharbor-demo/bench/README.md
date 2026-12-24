# Large history

Measures the console on 100,000 executions and 1,000,000 steps. Run from the root of the project:

```shell
export DEMO_SCENARIO=none
docker compose up -d --build db app-1

# When http://localhost:8080 answers, the tables exist:
docker compose exec -T db psql -q -v ON_ERROR_STOP=1 -U batchharbor < batchharbor-demo/bench/history-postgresql.sql
(cd batchharbor-ui && npm run bench)

# The same with the indexes:
docker compose exec -T db psql -q -v ON_ERROR_STOP=1 -U batchharbor < docs/sql/indexes-postgresql.sql
(cd batchharbor-ui && npm run bench)
docker compose down
```

MySQL: add `-f compose.yaml -f compose.mysql.yaml` to `docker compose`, use the `-mysql.sql` files and
`mysql -ubatchharbor -pbatchharbor batchharbor` instead of `psql ...`.
