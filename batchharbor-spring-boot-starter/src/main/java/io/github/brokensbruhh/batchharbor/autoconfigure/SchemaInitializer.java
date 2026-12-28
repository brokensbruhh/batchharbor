package io.github.brokensbruhh.batchharbor.autoconfigure;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.github.brokensbruhh.batchharbor.query.BatchTables;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.datasource.init.ScriptException;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionException;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Creates the BatchHarbor tables. Several nodes may do that at the same moment.
 */
final class SchemaInitializer {

	private static final Log logger = LogFactory.getLog(SchemaInitializer.class);

	private static final int MAX_ATTEMPTS = 10;

	private final DataSource dataSource;

	private final DatabaseDialect dialect;

	private final BatchHarborTables tables;

	SchemaInitializer(DataSource dataSource, DatabaseDialect dialect, BatchHarborTables tables) {
		this.dataSource = dataSource;
		this.dialect = dialect;
		this.tables = tables;
	}

	/**
	 * PostgreSQL fails CREATE TABLE IF NOT EXISTS when another node creates the same table at
	 * that moment. This can happen again with every next table, so one retry is not enough.
	 */
	void createTables() {
		lookForOldTables();
		ResourceDatabasePopulator schema = new ResourceDatabasePopulator(this.tables.schema(this.dialect));
		for (int attempt = 1;; attempt++) {
			try {
				DatabasePopulatorUtils.execute(schema, this.dataSource);
				return;
			}
			catch (ScriptException ex) {
				if (attempt == MAX_ATTEMPTS) {
					throw ex;
				}
				pause(attempt);
			}
		}
	}

	/** Up to 0.2.3 the tables were BATCHHARBOR_* for any prefix of Spring Batch. */
	private void lookForOldTables() {
		String old = BatchHarborTables.nextTo(BatchTables.DEFAULT_PREFIX).node();
		if (!this.tables.node().equals(old) && !exists(this.tables.node()) && exists(old)) {
			logger.warn("BatchHarbor creates " + this.tables.node() + " and other tables, although there is " + old
					+ ". If this application used it before an update, set batchharbor.schema.table-prefix=BATCHHARBOR_"
					+ " to go on with the old tables");
		}
	}

	/** In a transaction: without auto-commit a failed query would spoil the connection for the next one. */
	private boolean exists(String table) {
		JdbcTemplate jdbc = new JdbcTemplate(this.dataSource);
		try {
			new TransactionTemplate(new JdbcTransactionManager(this.dataSource)).executeWithoutResult(
					(status) -> jdbc.queryForList("SELECT NODE_ID FROM " + table + " WHERE 1 = 0"));
			return true;
		}
		catch (DataAccessException | TransactionException ex) {
			return false;
		}
	}

	private static void pause(int attempt) {
		try {
			Thread.sleep(20L * attempt);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted", ex);
		}
	}

}
