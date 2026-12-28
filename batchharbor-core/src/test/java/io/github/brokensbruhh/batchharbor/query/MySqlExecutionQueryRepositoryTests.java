package io.github.brokensbruhh.batchharbor.query;

import javax.sql.DataSource;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import org.springframework.jdbc.datasource.DriverManagerDataSource;

/** Skipped when Docker is not available. */
@Testcontainers(disabledWithoutDocker = true)
class MySqlExecutionQueryRepositoryTests extends AbstractExecutionQueryRepositoryTests {

	@Container
	private static final MySQLContainer mysql = new MySQLContainer("mysql:8.4").withUsername("root");

	@Override
	DataSource dataSource() {
		return new DriverManagerDataSource(mysql.getJdbcUrl(), mysql.getUsername(), mysql.getPassword());
	}

}
