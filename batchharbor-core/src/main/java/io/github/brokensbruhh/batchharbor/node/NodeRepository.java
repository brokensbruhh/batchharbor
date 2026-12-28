package io.github.brokensbruhh.batchharbor.node;

import java.time.Duration;
import java.util.Arrays;
import java.util.Optional;

import javax.sql.DataSource;

import org.jspecify.annotations.Nullable;

import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Stores node heartbeats and the node that runs each job execution. Writes in its own
 * transactions, otherwise they are lost when the connection pool turns auto-commit off.
 */
public class NodeRepository {

	private final JdbcClient jdbc;

	private final TransactionTemplate transaction;

	private final DatabaseDialect dialect;

	private final BatchHarborTables tables;

	public NodeRepository(DataSource dataSource, DatabaseDialect dialect, BatchHarborTables tables) {
		this(dataSource, dialect, tables, Duration.ofSeconds(10));
	}

	/**
	 * @param queryTimeout when to cancel a query, at least a second
	 */
	public NodeRepository(DataSource dataSource, DatabaseDialect dialect, BatchHarborTables tables,
			Duration queryTimeout) {
		JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
		jdbcTemplate.setQueryTimeout((int) queryTimeout.toSeconds());
		this.jdbc = JdbcClient.create(jdbcTemplate);
		this.transaction = new TransactionTemplate(new JdbcTransactionManager(dataSource));
		this.dialect = dialect;
		this.tables = tables;
	}

	/**
	 * Records a heartbeat, registering the node if it is not there yet.
	 */
	public void heartbeat(String nodeId, String hostName) {
		if (touch(nodeId) > 0) {
			return;
		}
		try {
			update("INSERT INTO " + this.tables.node() + " (NODE_ID, HOST_NAME, STARTED_AT, HEARTBEAT_AT) VALUES (?, ?, "
					+ this.dialect.utcNow() + ", " + this.dialect.utcNow() + ")", nodeId, hostName);
		}
		catch (DuplicateKeyException ex) {
			touch(nodeId);
		}
	}

	private int touch(String nodeId) {
		return update("UPDATE " + this.tables.node() + " SET HEARTBEAT_AT = " + this.dialect.utcNow()
				+ " WHERE NODE_ID = ?", nodeId);
	}

	private int update(String sql, @Nullable Object... params) {
		Integer rows = this.transaction
			.execute((status) -> this.jdbc.sql(sql).params(Arrays.asList(params)).update());
		return (rows != null) ? rows : 0;
	}

	/**
	 * Records the node of a new execution. Replaces the old row if the id is used again, for
	 * example after the Spring Batch tables have been created anew.
	 */
	public void bind(long jobExecutionId, String nodeId) {
		try {
			update("INSERT INTO " + this.tables.executionNode() + " (JOB_EXECUTION_ID, NODE_ID) VALUES (?, ?)",
					jobExecutionId, nodeId);
		}
		catch (DuplicateKeyException ex) {
			update("UPDATE " + this.tables.executionNode() + " SET NODE_ID = ?, FINISHED_AT = NULL, FAILURE_CAUSE = NULL "
					+ "WHERE JOB_EXECUTION_ID = ?", nodeId, jobExecutionId);
		}
	}

	/**
	 * @param ago how long ago the execution finished
	 */
	public void markFinished(long jobExecutionId, @Nullable String failureCause, Duration ago) {
		update("UPDATE " + this.tables.executionNode() + " SET FINISHED_AT = " + this.dialect.utcNow() + " - INTERVAL '"
				+ Math.max(ago.toSeconds(), 0) + "' SECOND, FAILURE_CAUSE = ? WHERE JOB_EXECUTION_ID = ?", failureCause,
				jobExecutionId);
	}

	public Optional<String> findFailureCause(long jobExecutionId) {
		return this.jdbc
			.sql("SELECT FAILURE_CAUSE FROM " + this.tables.executionNode()
					+ " WHERE JOB_EXECUTION_ID = ? AND FAILURE_CAUSE IS NOT NULL")
			.param(jobExecutionId)
			.query(String.class)
			.optional();
	}

	/**
	 * Whether the node really finished the execution. The status in BATCH_JOB_EXECUTION does
	 * not tell that: it becomes STOPPED as soon as a stop is requested.
	 */
	public boolean isFinished(long jobExecutionId) {
		return this.jdbc
			.sql("SELECT COUNT(*) FROM " + this.tables.executionNode()
					+ " WHERE JOB_EXECUTION_ID = ? AND FINISHED_AT IS NOT NULL")
			.param(jobExecutionId)
			.query(Integer.class)
			.single() > 0;
	}

	public Optional<String> findNodeId(long jobExecutionId) {
		return this.jdbc.sql("SELECT NODE_ID FROM " + this.tables.executionNode() + " WHERE JOB_EXECUTION_ID = ?")
			.param(jobExecutionId)
			.query(String.class)
			.optional();
	}

	/** State of the node that runs the execution. */
	public NodeLiveness liveness(long jobExecutionId, Duration staleAfter) {
		return liveness(this.tables.executionNode() + " e JOIN " + this.tables.node() + " n ON n.NODE_ID = e.NODE_ID "
				+ "WHERE e.JOB_EXECUTION_ID = ?", jobExecutionId, staleAfter);
	}

	public NodeLiveness nodeLiveness(String nodeId, Duration staleAfter) {
		return liveness(this.tables.node() + " n WHERE n.NODE_ID = ?", nodeId, staleAfter);
	}

	/** Counts nodes whose last heartbeat is within {@code staleAfter}. */
	public long countLiveNodes(Duration staleAfter) {
		return this.jdbc
			.sql("SELECT COUNT(*) FROM " + this.tables.node() + " n WHERE " + this.dialect.heartbeatAgeMillis()
					+ " <= :staleAfter")
			.param("staleAfter", staleAfter.toMillis())
			.query(Long.class)
			.single();
	}

	private NodeLiveness liveness(String from, Object id, Duration staleAfter) {
		return this.jdbc.sql("SELECT " + this.dialect.heartbeatAgeMillis() + " FROM " + from)
			.param(id)
			.query(Double.class)
			.optional()
			.map((age) -> (age > staleAfter.toMillis()) ? NodeLiveness.DEAD : NodeLiveness.ALIVE)
			.orElse(NodeLiveness.UNKNOWN);
	}

}
