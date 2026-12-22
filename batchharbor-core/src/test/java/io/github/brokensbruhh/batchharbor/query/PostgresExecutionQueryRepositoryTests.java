package io.github.brokensbruhh.batchharbor.query;

import java.io.IOException;

import javax.sql.DataSource;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;

class PostgresExecutionQueryRepositoryTests extends AbstractExecutionQueryRepositoryTests {

	private final EmbeddedPostgres postgres;

	PostgresExecutionQueryRepositoryTests() throws IOException {
		this.postgres = EmbeddedPostgres.start();
	}

	@Override
	DataSource dataSource() {
		return this.postgres.getPostgresDatabase();
	}

	@AfterAll
	void stopPostgres() throws IOException {
		this.postgres.close();
	}

}
