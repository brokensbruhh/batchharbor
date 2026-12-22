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

	private SchemaInitializer() {
	}

	/**
	 * PostgreSQL fails CREATE TABLE IF NOT EXISTS when another node creates the same table at
	 * that moment. This can happen again with every next table, so one retry is not enough.
	 */
	static void createTables(DataSource dataSource, DatabaseDialect dialect) {
		ResourceDatabasePopulator schema = new ResourceDatabasePopulator(
				new ClassPathResource(dialect.schemaLocation()));
		for (int attempt = 1;; attempt++) {
			try {
				DatabasePopulatorUtils.execute(schema, dataSource);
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
