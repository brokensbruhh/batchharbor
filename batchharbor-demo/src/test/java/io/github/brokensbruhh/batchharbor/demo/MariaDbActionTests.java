package io.github.brokensbruhh.batchharbor.demo;

import ch.vorburger.exec.ManagedProcessException;
import ch.vorburger.mariadb4j.DB;
import ch.vorburger.mariadb4j.DBConfigurationBuilder;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;

import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

/**
 * Runs the MySQL driver, schema and SQL against MariaDB, for developers without Docker. Does
 * not replace {@link MySqlActionTests}.
 */
@EnabledOnOs(value = OS.WINDOWS, architectures = "amd64")
class MariaDbActionTests extends AbstractActionTests {

	private static DB mariaDb;

	@DynamicPropertySource
	static void dataSource(DynamicPropertyRegistry registry) throws ManagedProcessException {
		mariaDb = DB.newEmbeddedDB(DBConfigurationBuilder.newBuilder().setPort(0).build());
		mariaDb.start();
		mariaDb.createDB("batchharbor");
		registry.add("spring.datasource.url",
				() -> "jdbc:mysql://localhost:" + mariaDb.getConfiguration().getPort() + "/batchharbor");
		registry.add("spring.datasource.username", () -> "root");
		registry.add("spring.datasource.password", () -> "");
	}

	@AfterAll
	static void stopMariaDb() throws ManagedProcessException {
		mariaDb.stop();
	}

}
