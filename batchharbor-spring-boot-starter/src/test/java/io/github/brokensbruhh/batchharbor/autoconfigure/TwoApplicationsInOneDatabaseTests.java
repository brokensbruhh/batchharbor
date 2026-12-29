package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import javax.sql.DataSource;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.batch.autoconfigure.BatchAutoConfiguration;
import org.springframework.boot.batch.jdbc.autoconfigure.BatchJdbcAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;

import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;

import static org.assertj.core.api.Assertions.assertThat;

/** Each application has its own Spring Batch tables, so the ids of their executions are the same. */
class TwoApplicationsInOneDatabaseTests {

	private EmbeddedPostgres postgres;

	private JdbcTemplate jdbc;

	@BeforeEach
	void startPostgres() throws IOException {
		this.postgres = EmbeddedPostgres.start();
		this.jdbc = new JdbcTemplate(this.postgres.getPostgresDatabase());
	}

	@AfterEach
	void stopPostgres() throws IOException {
		this.postgres.close();
	}

	@Test
	void doNotMixUpTheirExecutions() throws Exception {
		this.jdbc.execute("CREATE SCHEMA BILLING");
		application("ORDERS_BATCH_").run((orders) -> application("BILLING.BATCH_").run((billing) -> {
			long order = runJob(orders);
			long bill = runJob(billing);

			assertThat(bill).isEqualTo(order);
			check(orders, order, "ORDERS_BATCH_");
			check(billing, bill, "BILLING.BATCH_");
		}));
	}

	@Test
	void mayKeepTheTablesOfVersion02() throws Exception {
		application("ORDERS_BATCH_").withPropertyValues("batchharbor.schema.table-prefix=BATCHHARBOR_").run((orders) -> {
			long order = runJob(orders);
			assertThat(this.jdbc.queryForList("SELECT JOB_EXECUTION_ID FROM BATCHHARBOR_EXECUTION_NODE", Long.class))
				.containsExactly(order);
		});
	}

	private ApplicationContextRunner application(String prefix) throws Exception {
		String schema = new ClassPathResource("org/springframework/batch/core/schema-postgresql.sql")
			.getContentAsString(StandardCharsets.UTF_8);
		this.jdbc.execute(schema.replace("BATCH_", prefix));
		return new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(DataSourceTransactionManagerAutoConfiguration.class,
					BatchAutoConfiguration.class, BatchJdbcAutoConfiguration.class, BatchHarborAutoConfiguration.class))
			.withPropertyValues("spring.batch.jdbc.table-prefix=" + prefix, "spring.batch.job.enabled=false",
					"batchharbor.schema.initialize=true")
			.withBean(DataSource.class, this.postgres::getPostgresDatabase)
			.withUserConfiguration(FailingJob.class);
	}

	private long runJob(ApplicationContext application) throws Exception {
		return application.getBean(JobOperator.class).start(application.getBean(Job.class), new JobParameters()).getId();
	}

	private void check(ApplicationContext application, long execution, String prefix) {
		NodeRepository nodes = application.getBean(NodeRepository.class);
		assertThat(nodes.findNodeId(execution)).contains(application.getBean(NodeHeartbeat.class).nodeId());
		assertThat(nodes.findFailureCause(execution).orElseThrow()).contains("failed in " + prefix);
	}

	static class FailingJob {

		@Bean
		Job job(JobRepository jobRepository, Environment environment) {
			return new JobBuilder("job", jobRepository).start(new StepBuilder("step", jobRepository)
				.tasklet((contribution, context) -> {
					throw new IllegalStateException("failed in " + environment.getProperty("spring.batch.jdbc.table-prefix"));
				})
				.build()).build();
		}

	}

}
