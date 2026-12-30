package io.github.brokensbruhh.batchharbor.cleanup;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.github.brokensbruhh.batchharbor.query.BatchTables;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Prunes obsolete BatchHarbor rows: execution-node links whose Spring Batch executions were purged,
 * and expired node rows with no remaining references. Never modifies Spring Batch or audit tables.
 */
public class NodeCleanup implements SmartLifecycle {

	private static final Log logger = LogFactory.getLog(NodeCleanup.class);

	/** Without an index the query for the orphans reads the whole table. */
	public static final Duration QUERY_TIMEOUT = Duration.ofMinutes(10);

	private static final int BATCH_SIZE = 1000;

	/** Delay initial cleanup until after application startup completes. */
	private static final Duration INITIAL_DELAY = Duration.ofMinutes(10);

	private static final Duration PERIOD = Duration.ofDays(1);

	private final JdbcClient jdbc;

	private final TransactionTemplate transaction;

	private final String orphans;

	private final String nodes;

	private final String deleteNodes;

	private final String deleteLinks;

	private volatile ScheduledExecutorService scheduler;

	/**
	 * @param retention minimum age after the node's last heartbeat before pruning
	 */
	public NodeCleanup(DataSource dataSource, DatabaseDialect dialect, BatchTables batch, BatchHarborTables tables,
			Duration retention) {
		JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
		jdbcTemplate.setQueryTimeout((int) QUERY_TIMEOUT.toSeconds());
		this.jdbc = JdbcClient.create(jdbcTemplate);
		this.transaction = new TransactionTemplate(new JdbcTransactionManager(dataSource));
		String cutoff = dialect.utcNow() + " - INTERVAL '" + retention.toSeconds() + "' SECOND";
		String node = tables.node();
		// PostgreSQL does not derive the lower bound of one table from the other.
		this.orphans = "SELECT x.JOB_EXECUTION_ID FROM " + tables.executionNode() + " x LEFT JOIN " + node
				+ " n ON n.NODE_ID = x.NODE_ID LEFT JOIN " + batch.jobExecution()
				+ " e ON e.JOB_EXECUTION_ID = x.JOB_EXECUTION_ID AND e.JOB_EXECUTION_ID > :last "
				+ "WHERE x.JOB_EXECUTION_ID > :last AND e.JOB_EXECUTION_ID IS NULL AND (x.FINISHED_AT < " + cutoff
				+ " OR n.HEARTBEAT_AT < " + cutoff + ") ORDER BY x.JOB_EXECUTION_ID LIMIT " + BATCH_SIZE;
		// An unfinished action locks its execution until its node is known to be dead, so that
		// node has to stay.
		String unused = node + ".HEARTBEAT_AT < " + cutoff + " AND NOT EXISTS (SELECT 1 FROM " + tables.executionNode()
				+ " x WHERE x.NODE_ID = " + node + ".NODE_ID) AND NOT EXISTS (SELECT 1 FROM " + tables.audit()
				+ " a WHERE a.NODE_ID = " + node + ".NODE_ID AND a.ACTIVE_EXECUTION_ID IS NOT NULL)";
		this.nodes = "SELECT NODE_ID FROM " + node + " WHERE NODE_ID > :last AND " + unused
				+ " ORDER BY NODE_ID LIMIT " + BATCH_SIZE;
		// Re-check predicates in DELETE in case a node resumed or acquired a lock after SELECT.
		this.deleteNodes = "DELETE FROM " + node + " WHERE NODE_ID IN (:ids) AND " + unused;
		this.deleteLinks = "DELETE FROM " + tables.executionNode() + " WHERE JOB_EXECUTION_ID IN (:ids)";
	}

	/** Several nodes may do it at the same time. */
	public void clean() {
		int links = deleteAll(this.orphans, Long.class, Long.MIN_VALUE, this.deleteLinks);
		int nodes = deleteAll(this.nodes, String.class, "", this.deleteNodes);
		if (links + nodes > 0) {
			logger.info("BatchHarbor pruned " + nodes + " expired nodes and " + links + " orphaned execution links");
		}
	}

	/**
	 * Finds the rows first and deletes them by id. In MySQL a DELETE with a subquery would lock
	 * the table where Spring Batch writes its progress.
	 * @param first a value below every id
	 */
	private <T> int deleteAll(String select, Class<T> idType, T first, String delete) {
		int total = 0;
		T last = first;
		while (true) {
			// Continues after the previous portion instead of reading the rows that stay once more.
			List<T> ids = this.jdbc.sql(select).param("last", last).query(idType).list();
			if (ids.isEmpty()) {
				return total;
			}
			Integer deleted = this.transaction
				.execute((status) -> this.jdbc.sql(delete).param("ids", ids).update());
			total += (deleted != null) ? deleted : 0;
			// Nothing deleted: another node is cleaning up right now.
			if (ids.size() < BATCH_SIZE || deleted == null || deleted == 0) {
				return total;
			}
			last = ids.get(ids.size() - 1);
		}
	}

	@Override
	public synchronized void start() {
		if (this.scheduler != null) {
			return;
		}
		this.scheduler = Executors.newSingleThreadScheduledExecutor((task) -> {
			Thread thread = new Thread(task, "batchharbor-cleanup");
			thread.setDaemon(true);
			return thread;
		});
		this.scheduler.scheduleWithFixedDelay(this::cleanQuietly, INITIAL_DELAY.toMillis(), PERIOD.toMillis(),
				TimeUnit.MILLISECONDS);
	}

	private void cleanQuietly() {
		try {
			clean();
		}
		catch (Throwable ex) {
			// Any uncaught throwable, including an Error, cancels the scheduled task.
			logger.warn("BatchHarbor could not delete old nodes: " + ex.getMessage());
		}
	}

	@Override
	public synchronized void stop() {
		if (this.scheduler != null) {
			this.scheduler.shutdownNow();
			this.scheduler = null;
		}
	}

	@Override
	public boolean isRunning() {
		return this.scheduler != null;
	}

}
