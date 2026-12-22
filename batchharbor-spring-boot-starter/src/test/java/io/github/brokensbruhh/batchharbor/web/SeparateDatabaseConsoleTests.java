package io.github.brokensbruhh.batchharbor.web;

import java.util.List;
import java.util.UUID;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.action.ActionRecord;
import io.github.brokensbruhh.batchharbor.action.ActionRequest;
import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.ActionStatus;
import io.github.brokensbruhh.batchharbor.action.ActionType;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.batch.autoconfigure.BatchTransactionManager;
import org.springframework.boot.batch.jdbc.autoconfigure.BatchDataSource;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;

/** Business data in one database, Spring Batch metadata in another. */
class SeparateDatabaseConsoleTests extends AbstractConsoleTests {

	private final ConsoleClient console;

	@Autowired
	private DataSource business;

	@Autowired
	@Qualifier("batchDatabase")
	private DataSource batch;

	@Autowired
	private ActionService actions;

	SeparateDatabaseConsoleTests(@LocalServerPort int port) {
		this.console = new ConsoleClient(port, "/batchharbor/api");
	}

	private static List<String> tables(DataSource dataSource) {
		return new JdbcTemplate(dataSource).queryForList("SELECT table_name FROM information_schema.tables "
				+ "WHERE table_name LIKE 'batch%'", String.class);
	}

	@Test
	void readsAndActsInTheDatabaseOfSpringBatch() throws Exception {
		assertThat(tables(this.business)).isEmpty();
		assertThat(tables(this.batch)).contains("batch_job_execution", "batchharbor_node", "batchharbor_audit");

		JobExecution failed = run(this.leaking, new JobParametersBuilder().addLong("number", 1L).toJobParameters());
		ActionRecord restart = this.actions.execute(new ActionRequest(UUID.randomUUID().toString(), failed.getId(),
				ActionType.RESTART, "anna", null, null));

		assertThat(restart.status()).isEqualTo(ActionStatus.SUCCEEDED);
		JsonNode details = this.console.json("/executions/" + restart.newExecutionId());
		assertThat(details.get("attempts")).hasSize(2);
		assertThat(details.get("execution").get("node").get("hostName").asString()).isNotBlank();
		assertThat(this.console.json("/audit").get("items")).hasSize(1);
	}

	@Configuration
	@EnableAutoConfiguration(excludeName = {
			"org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
			"org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration",
			"org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
			"org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration" })
	@Import(TestJobs.class)
	static class TwoDatabases {

		@Bean
		@Primary
		DataSource businessDatabase(DataSourceProperties properties) {
			return properties.initializeDataSourceBuilder().build();
		}

		@Bean
		@Primary
		PlatformTransactionManager businessTransactions(DataSource businessDatabase) {
			return new JdbcTransactionManager(businessDatabase);
		}

		@Bean(defaultCandidate = false)
		@BatchDataSource
		DataSource batchDatabase(DataSource businessDatabase, @Value("${spring.datasource.url}") String url) {
			new JdbcTemplate(businessDatabase).execute("CREATE DATABASE batch_metadata");
			return DataSourceBuilder.create()
				.url(url.replace("/postgres?", "/batch_metadata?"))
				.username("postgres")
				.password("postgres")
				.build();
		}

		@Bean(defaultCandidate = false)
		@BatchTransactionManager
		PlatformTransactionManager batchTransactions(@Qualifier("batchDatabase") DataSource batchDatabase) {
			return new JdbcTransactionManager(batchDatabase);
		}

	}

}
