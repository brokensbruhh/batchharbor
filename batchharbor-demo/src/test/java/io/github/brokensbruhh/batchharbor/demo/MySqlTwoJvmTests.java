package io.github.brokensbruhh.batchharbor.demo;

import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.mysql.MySQLContainer;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/** Skipped when Docker is not available. */
@Testcontainers(disabledWithoutDocker = true)
class MySqlTwoJvmTests extends AbstractTwoJvmTests {

	@Container
	private static final MySQLContainer mysql = new MySQLContainer("mysql:8.4");

	@DynamicPropertySource
	static void dataSource(DynamicPropertyRegistry registry) {
		registry.add("spring.datasource.url", mysql::getJdbcUrl);
		registry.add("spring.datasource.username", mysql::getUsername);
		registry.add("spring.datasource.password", mysql::getPassword);
	}

}
