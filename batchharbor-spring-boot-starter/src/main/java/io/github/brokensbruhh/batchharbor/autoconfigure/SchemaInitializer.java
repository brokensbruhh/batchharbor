package io.github.brokensbruhh.batchharbor.autoconfigure;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.datasource.init.ScriptException;

/**
 * Creates the BATCHHARBOR_* tables. Several nodes may do that at the same moment.
 */
final class SchemaInitializer {

	private static final int MAX_ATTEMPTS = 10;

	private final DataSource dataSource;

	private final DatabaseDialect dialect;

	SchemaInitializer(DataSource dataSource, DatabaseDialect dialect) {
		this.dataSource = dataSource;
		this.dialect = dialect;
	}

	/**
	 * PostgreSQL fails CREATE TABLE IF NOT EXISTS when another node creates the same table at
	 * that moment. This can happen again with every next table, so one retry is not enough.
	 */
	void createTables() {
		ResourceDatabasePopulator schema = new ResourceDatabasePopulator(
				new ClassPathResource(this.dialect.schemaLocation()));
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
