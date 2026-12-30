package io.github.brokensbruhh.batchharbor.query;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import org.jspecify.annotations.Nullable;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

/**
 * Creates the original Spring Batch schema with a given prefix and fills it by hand, because
 * some states are hard to reach with real jobs.
 */
class BatchFixture {

	private final JdbcTemplate jdbc;

	private final String prefix;

	private final BatchHarborTables ownTables;

	private final DatabaseDialect dialect;

	private long lastId;

	BatchFixture(DataSource dataSource, String prefix) {
		this.jdbc = new JdbcTemplate(dataSource);
		this.prefix = prefix;
		this.ownTables = BatchHarborTables.nextTo(prefix);
		this.dialect = DatabaseDialect.detect(dataSource);
	}

	void createSchema() {
		int dot = this.prefix.indexOf('.');
		if (dot > 0) {
			this.jdbc.execute("CREATE SCHEMA " + this.prefix.substring(0, dot));
		}
		String name = this.dialect.name().toLowerCase();
		DatabasePopulatorUtils.execute(new ResourceDatabasePopulator(
				batchSchema("org/springframework/batch/core/schema-" + name + ".sql"),
				this.ownTables.schema(this.dialect)), this.jdbc.getDataSource());
	}

	private ByteArrayResource batchSchema(String location) {
		try {
			String sql = new ClassPathResource(location).getContentAsString(StandardCharsets.UTF_8);
			return new ByteArrayResource(sql.replace("BATCH_", this.prefix).getBytes(StandardCharsets.UTF_8));
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

	void clear() {
		for (String table : new String[] { "STEP_EXECUTION", "JOB_EXECUTION_PARAMS", "JOB_EXECUTION",
				"JOB_INSTANCE" }) {
			this.jdbc.update("DELETE FROM " + this.prefix + table);
		}
		this.jdbc.update("DELETE FROM " + this.ownTables.executionNode());
		this.jdbc.update("DELETE FROM " + this.ownTables.node());
	}

	long instance(String jobName) {
		long id = ++this.lastId;
		this.jdbc.update("INSERT INTO " + this.prefix
				+ "JOB_INSTANCE (JOB_INSTANCE_ID, VERSION, JOB_NAME, JOB_KEY) VALUES (?, 0, ?, ?)", id, jobName,
				"key-" + id);
		return id;
	}

	long execution(String jobName, @Nullable String status) {
		LocalDateTime start = LocalDateTime.of(2026, 12, 21, 2, 0);
		return execution(instance(jobName), status, start, start.plusMinutes(3));
	}

	long execution(long instanceId, @Nullable String status, LocalDateTime start, @Nullable LocalDateTime end) {
		long id = ++this.lastId;
		this.jdbc.update("INSERT INTO " + this.prefix + "JOB_EXECUTION (JOB_EXECUTION_ID, VERSION, JOB_INSTANCE_ID, "
				+ "CREATE_TIME, START_TIME, END_TIME, STATUS, EXIT_CODE, EXIT_MESSAGE) VALUES (?, 0, ?, ?, ?, ?, ?, ?, '')",
				id, instanceId, start, start, end, status, status);
		return id;
	}

	/** Adds completed executions, each in its own instance. */
	void executions(String jobName, int count) {
		LocalDateTime start = LocalDateTime.of(2026, 12, 21, 2, 0);
		List<Object[]> instances = new ArrayList<>();
		List<Object[]> executions = new ArrayList<>();
		for (int i = 0; i < count; i++) {
			long id = ++this.lastId;
			instances.add(new Object[] { id, jobName, "key-" + id });
			executions.add(new Object[] { id, id, start, start, start });
		}
		this.jdbc.batchUpdate("INSERT INTO " + this.prefix
				+ "JOB_INSTANCE (JOB_INSTANCE_ID, VERSION, JOB_NAME, JOB_KEY) VALUES (?, 0, ?, ?)", instances);
		this.jdbc.batchUpdate("INSERT INTO " + this.prefix + "JOB_EXECUTION (JOB_EXECUTION_ID, VERSION, "
				+ "JOB_INSTANCE_ID, CREATE_TIME, START_TIME, END_TIME, STATUS, EXIT_CODE, EXIT_MESSAGE) "
				+ "VALUES (?, 0, ?, ?, ?, ?, 'COMPLETED', 'COMPLETED', '')", executions);
	}

	void parameter(long executionId, String name, String type, String value, boolean identifying) {
		this.jdbc.update("INSERT INTO " + this.prefix + "JOB_EXECUTION_PARAMS (JOB_EXECUTION_ID, PARAMETER_NAME, "
				+ "PARAMETER_TYPE, PARAMETER_VALUE, IDENTIFYING) VALUES (?, ?, ?, ?, ?)", executionId, name, type, value,
				identifying ? "Y" : "N");
	}

	void step(long executionId, String name, String status, LocalDateTime start, @Nullable LocalDateTime end) {
		step(executionId, name, status, status, start, end);
	}

	void step(long executionId, String name, String status, String exitCode, LocalDateTime start,
			@Nullable LocalDateTime end) {
		this.jdbc.update("INSERT INTO " + this.prefix + "STEP_EXECUTION (STEP_EXECUTION_ID, VERSION, STEP_NAME, "
				+ "JOB_EXECUTION_ID, CREATE_TIME, START_TIME, END_TIME, STATUS, EXIT_CODE, COMMIT_COUNT, READ_COUNT, FILTER_COUNT, "
				+ "WRITE_COUNT, READ_SKIP_COUNT, WRITE_SKIP_COUNT, PROCESS_SKIP_COUNT, ROLLBACK_COUNT, EXIT_MESSAGE) "
				+ "VALUES (?, 0, ?, ?, ?, ?, ?, ?, ?, 7, 100, 5, 90, 1, 2, 3, 4, 'boom')", ++this.lastId, name,
				executionId, start, start, end, status, exitCode);
	}

	/** Records which node runs the execution and how long ago the node was seen. */
	void node(long executionId, int heartbeatAgeSeconds, boolean finished) {
		String nodeId = "node-" + executionId;
		String now = (this.dialect == DatabaseDialect.MYSQL) ? "UTC_TIMESTAMP(3)"
				: "(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')";
		this.jdbc.update("INSERT INTO " + this.ownTables.node()
				+ " (NODE_ID, HOST_NAME, STARTED_AT, HEARTBEAT_AT) VALUES (?, 'app-2', " + now + ", " + now + " - INTERVAL '" + heartbeatAgeSeconds + "' SECOND)", nodeId);
		this.jdbc.update("INSERT INTO " + this.ownTables.executionNode()
				+ " (JOB_EXECUTION_ID, NODE_ID, FINISHED_AT, FAILURE_CAUSE) VALUES (?, ?, " + (finished ? now : "NULL") + ", 'root cause')", executionId, nodeId);
	}

}
