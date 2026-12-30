# Contributing to BatchHarbor

Open a [GitHub issue](https://github.com/brokensbruhh/batchharbor/issues) for bugs, fixes, or feature ideas.

For bigger changes, open an issue first before writing code.

## Requirements

- JDK 17+ (JDK 21 recommended; Maven compiles to Java 17 bytecode)
- Docker (required for MySQL Testcontainers tests and end-to-end browser tests)
- Node.js is downloaded automatically by Maven when building `batchharbor-ui`

## Building and testing

```shell
# Full build, UI unit tests, and Java unit/integration tests. Fails if the test coverage drops
./mvnw verify

# Fast Java-only iteration (skips npm rebuild)
./mvnw test -Dskip.npm

# Windows PowerShell (quote properties containing dots)
.\mvnw.cmd test '-Dskip.npm'
```

To work on the UI with live reload against a running demo:

```shell
cd batchharbor-ui
npm ci
npm test
npm run dev
```

To run browser end-to-end tests against Docker Compose:

```shell
docker compose down -v && docker compose up --build -d
cd batchharbor-ui && npm run e2e
```

## Guidelines

- Never write to Spring Batch `BATCH_*` tables directly; state transitions must go through `JobOperator`.
- Keep eligibility and warning logic in `ActionPolicy` (`batchharbor-core`). Do not duplicate policy rules in the frontend.
- Keep `batchharbor-core` free of `spring-webmvc` and Servlet API dependencies.
- Keep the console isolated from the host app: use `RouterFunction`, the private `JsonMapper`, relative URLs, and no external CDN assets.
- Test SQL changes against both PostgreSQL and MySQL.
- Use tabs for Java indentation (Spring Java Format style) and 2 spaces for TypeScript, CSS, XML, YAML, and JSON (see `.editorconfig`).
