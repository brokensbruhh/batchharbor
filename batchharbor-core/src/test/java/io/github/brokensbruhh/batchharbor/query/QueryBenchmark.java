package io.github.brokensbruhh.batchharbor.query;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import javax.sql.DataSource;

import com.mysql.cj.jdbc.MysqlDataSource;
import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import org.testcontainers.mysql.MySQLContainer;

import org.springframework.core.io.FileSystemResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.mockito.Mockito.mock;

/**
 * Not a part of the build. Run with {@code mvnw test -pl batchharbor-core -Dtest=QueryBenchmark}.
 * One year of history: 100,000 executions, 10 steps and 3 parameters each. For a longer one add
 * {@code -Dbench.executions=1000000}, it needs a few minutes and 5 GB of disk. Half of the history
 * is one frequent job, and one rare job ran only long ago.
 */
class QueryBenchmark {

	private static final int EXECUTIONS = Integer.getInteger("bench.executions", 100_000);

	private static final int SECONDS_BETWEEN = 365 * 24 * 3600 / EXECUTIONS;

	private static final int RUNS = 15;

	@Test
	void postgres() throws IOException {
		try (EmbeddedPostgres postgres = EmbeddedPostgres.start()) {
			run("PostgreSQL", postgres.getPostgresDatabase(), "generate_series(1, %d) AS s(N)",
					"(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')", "%s - N * INTERVAL '1' SECOND * " + SECONDS_BETWEEN, "ANALYZE");
		}
	}

	@Test
	void mysql() {
		try (MySQLContainer mysql = new MySQLContainer("mysql:8.4")) {
			mysql.start();
			MysqlDataSource dataSource = new MysqlDataSource();
			dataSource.setUrl(mysql.getJdbcUrl());
			dataSource.setUser(mysql.getUsername());
			dataSource.setPassword(mysql.getPassword());
			String digits = "(SELECT 0 D UNION ALL SELECT 1 UNION ALL SELECT 2 UNION ALL SELECT 3 UNION ALL SELECT 4 "
					+ "UNION ALL SELECT 5 UNION ALL SELECT 6 UNION ALL SELECT 7 UNION ALL SELECT 8 UNION ALL SELECT 9)";
			String numbers = "(SELECT 1 + a.D + 10 * b.D + 100 * c.D + 1000 * d.D + 10000 * e.D + 100000 * f.D AS N FROM "
					+ digits + " a, " + digits + " b, " + digits + " c, " + digits + " d, " + digits + " e, " + digits
					+ " f) s WHERE N <= %d";
			run("MySQL", dataSource, numbers, "UTC_TIMESTAMP(3)", "%s - INTERVAL N * " + SECONDS_BETWEEN + " SECOND",
					"ANALYZE TABLE BATCH_JOB_INSTANCE, BATCH_JOB_EXECUTION, BATCH_STEP_EXECUTION, "
							+ "BATCH_JOB_EXECUTION_PARAMS, BATCHHARBOR_EXECUTION_NODE");
		}
	}

	private void run(String name, DataSource target, String numbers, String now, String ago, String analyze) {
		// One connection: the cost of connecting is not what we measure.
		SingleConnectionDataSource dataSource = new SingleConnectionDataSource(connect(target), true);
		JdbcTemplate jdbc = new JdbcTemplate(dataSource);
		new BatchFixture(dataSource, "BATCH_").createSchema();
		String from = " FROM " + numbers.formatted(EXECUTIONS);
		// N counts from the newest to the oldest, ids grow with time.
		String id = "(" + EXECUTIONS + " + 1 - N)";
		String time = ago.formatted(now);
		String job = "CASE WHEN N > " + EXECUTIONS * 9L / 10 + " AND MOD(N, 1000) = 0 THEN 'rare' "
				+ "WHEN MOD(N, 2) = 0 THEN 'frequent' ELSE CONCAT('job', MOD(N, 200)) END";
		jdbc.update("INSERT INTO BATCH_JOB_INSTANCE SELECT " + id + ", 0, " + job + ", " + id + from);
		jdbc.update("INSERT INTO BATCH_JOB_EXECUTION SELECT " + id + ", 0, " + id + ", " + time + ", " + time + ", "
				+ time + ", CASE WHEN N = 90000 THEN 'STARTED' WHEN MOD(N, 50) = 0 THEN 'FAILED' ELSE 'COMPLETED' END, "
				+ "'X', CASE WHEN MOD(N, 50) = 0 THEN REPEAT('x', 2500) ELSE '' END, " + time + from);
		jdbc.update("INSERT INTO BATCHHARBOR_NODE VALUES ('dead', 'app-1', " + now + ", " + now + " - INTERVAL '1' DAY)");
		jdbc.update("INSERT INTO BATCHHARBOR_EXECUTION_NODE SELECT " + id + ", 'dead', CASE WHEN N = 90000 THEN NULL ELSE "
				+ time + " END, NULL" + from);
		for (int i = 0; i < 10; i++) {
			jdbc.update("INSERT INTO BATCH_STEP_EXECUTION SELECT " + id + " * 10 + " + i + ", 0, 'step" + i + "', " + id
					+ ", " + time + ", " + time + ", " + time + ", 'COMPLETED', 1, 1, 0, 1, 0, 0, 0, 0, 'X', '', " + time
					+ from);
		}
		for (int i = 0; i < 3; i++) {
			jdbc.update("INSERT INTO BATCH_JOB_EXECUTION_PARAMS SELECT " + id + ", 'p" + i
					+ "', 'java.lang.String', 'value', 'Y'" + from);
		}
		jdbc.execute(analyze);

		Map<String, Long> before = measure(dataSource);
		DatabasePopulatorUtils.execute(
				new ResourceDatabasePopulator(
						new FileSystemResource("../docs/sql/indexes-" + name.toLowerCase() + ".sql")),
				dataSource);
		jdbc.execute(analyze);
		Map<String, Long> after = measure(dataSource);
		before.forEach((query, millis) -> System.out.printf("BENCH %-10s %-22s %5d ms -> %5d ms%n", name, query, millis,
				after.get(query)));
	}

	private static Connection connect(DataSource dataSource) {
		try {
			return dataSource.getConnection();
		}
		catch (SQLException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private Map<String, Long> measure(DataSource dataSource) {
		ExecutionQueryRepository queries = new ExecutionQueryRepository(dataSource, DatabaseDialect.detect(dataSource),
				new BatchTables("BATCH_"), BatchHarborTables.nextTo("BATCH_"), ZoneOffset.UTC,
				new NodeHeartbeat(mock(NodeRepository.class), Duration.ofSeconds(10), Duration.ofSeconds(60)), Clock.systemUTC());
		Instant dayAgo = Instant.now().minus(1, ChronoUnit.DAYS);
		Map<String, Long> result = new LinkedHashMap<>();
		result.put("first page", median(() -> queries.findExecutions(ExecutionFilter.all(), null, 50)));
		result.put("deep page", median(() -> queries.findExecutions(ExecutionFilter.all(), 1_000L, 50)));
		for (String job : List.of("frequent", "job7", "rare", "none")) {
			ExecutionFilter filter = new ExecutionFilter(job, Set.of(), null, null);
			result.put("job: " + job, median(() -> queries.findExecutions(filter, null, 50)));
		}
		result.put("failed", median(
				() -> queries.findExecutions(ExecutionFilter.ofStates(ExecutionState.FAILED), null, 50)));
		result.put("stuck", median(
				() -> queries.findExecutions(ExecutionFilter.ofStates(ExecutionState.STUCK), null, 50)));
		result.put("last 24 hours", median(
				() -> queries.findExecutions(new ExecutionFilter(null, Set.of(), dayAgo, null), null, 50)));
		result.put("details", median(() -> queries.findExecution(EXECUTIONS / 2)));
		result.put("overview", median(() -> queries.countByState(dayAgo)));
		result.put("jobs", median(queries::findLatestExecutionOfEachJob));
		result.put("dashboard (full)", median(() -> queries.findDashboard(dayAgo)));
		ExecutionQueryRepository.DashboardReader reader = queries.dashboardReader();
		result.put("dashboard (reader)", median(() -> reader.read(dayAgo)));
		return result;
	}

	private static long median(Runnable query) {
		long[] millis = new long[RUNS];
		for (int i = 0; i < 3; i++) {
			query.run();
		}
		for (int i = 0; i < RUNS; i++) {
			long start = System.nanoTime();
			query.run();
			millis[i] = Duration.ofNanos(System.nanoTime() - start).toMillis();
		}
		Arrays.sort(millis);
		return millis[RUNS / 2];
	}

}
