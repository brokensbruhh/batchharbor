package io.github.brokensbruhh.batchharbor.web;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import org.springframework.batch.core.configuration.annotation.EnableBatchProcessing;
import org.springframework.batch.core.configuration.annotation.EnableJdbcJobRepository;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.jdbc.DataSourceBuilder;
import org.springframework.boot.jdbc.autoconfigure.DataSourceProperties;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;

/** Two equal databases, and only the annotation of Spring Batch tells which one it uses. */
class AnnotatedRepositoryConsoleTests extends AbstractConsoleTests {

	private final ConsoleClient console;

	AnnotatedRepositoryConsoleTests(@LocalServerPort int port) {
		this.console = new ConsoleClient(port, "/batchharbor/api");
	}

	@Test
	void readsTheTablesNamedInTheAnnotation() throws Exception {
		JobExecution execution = run(this.good, new JobParameters());

		JsonNode page = this.console.json("/executions?job=good");

		assertThat(page.get("items")).hasSize(1);
		assertThat(page.get("items").get(0).get("id").asLong()).isEqualTo(execution.getId());
		assertThat(page.get("items").get(0).get("node").get("hostName").asString()).isNotBlank();
	}

	@Configuration
	@EnableBatchProcessing
	@EnableJdbcJobRepository(dataSourceRef = "batchDatabase", transactionManagerRef = "batchTransactions",
			tablePrefix = "APP_BATCH_")
	@EnableAutoConfiguration(excludeName = {
			"org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
			"org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration",
			"org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
			"org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration" })
	@Import(TestJobs.class)
	static class Application {

		@Bean
		DataSource businessDatabase(DataSourceProperties properties) {
			return properties.initializeDataSourceBuilder().build();
		}

		@Bean
		DataSource batchDatabase(@Qualifier("businessDatabase") DataSource businessDatabase,
				@Value("${spring.datasource.url}") String url) throws IOException {
			new JdbcTemplate(businessDatabase).execute("CREATE DATABASE batch_metadata");
			DataSource dataSource = DataSourceBuilder.create()
				.url(url.replace("/postgres?", "/batch_metadata?"))
				.username("postgres")
				.password("postgres")
				.build();
			String schema = new ClassPathResource("org/springframework/batch/core/schema-postgresql.sql")
				.getContentAsString(StandardCharsets.UTF_8);
			new JdbcTemplate(dataSource).execute(schema.replace("BATCH_", "APP_BATCH_"));
			return dataSource;
		}

		@Bean
		@Primary
		PlatformTransactionManager batchTransactions(@Qualifier("batchDatabase") DataSource batchDatabase) {
			return new JdbcTransactionManager(batchDatabase);
		}

	}

}
