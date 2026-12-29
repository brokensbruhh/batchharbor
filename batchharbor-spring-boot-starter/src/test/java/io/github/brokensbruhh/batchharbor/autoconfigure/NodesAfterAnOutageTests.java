package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import io.github.brokensbruhh.batchharbor.action.ActionDecision;
import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.ActionType;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionDetails;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;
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
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.batch.autoconfigure.BatchAutoConfiguration;
import org.springframework.boot.batch.jdbc.autoconfigure.BatchJdbcAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.AbstractDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/** A console and a worker lose the database for longer than {@code stale-after}. */
class NodesAfterAnOutageTests {

	private static final long LOST_LONG_AGO = 1000;

	private final AtomicBoolean consoleIsCutOff = new AtomicBoolean();

	private final AtomicBoolean workerIsCutOff = new AtomicBoolean();

	private EmbeddedPostgres postgres;

	private HikariDataSource pool;

	private JdbcTemplate jdbc;

	@BeforeEach
	void startPostgres() throws IOException {
		this.postgres = EmbeddedPostgres.start();
		// Opening a connection for every query is slow on Windows, and the worker has only 2 seconds.
		this.pool = new HikariDataSource();
		this.pool.setDataSource(this.postgres.getPostgresDatabase());
		new ResourceDatabasePopulator(new ClassPathResource("org/springframework/batch/core/schema-postgresql.sql"))
			.execute(this.pool);
		this.jdbc = new JdbcTemplate(this.pool);
	}

	@AfterEach
	void stopPostgres() throws IOException {
		LongJob.end.countDown();
		this.pool.close();
		this.postgres.close();
	}

	@Test
	void aLiveNodeHasTimeToReport() {
		application(this.consoleIsCutOff).run((console) -> application(this.workerIsCutOff).run((worker) -> {
			long id = startJob(worker);
			loseAnotherNode();
			assertThat(state(console, id)).isEqualTo(ExecutionState.RUNNING);

			this.consoleIsCutOff.set(true);
			this.workerIsCutOff.set(true);
			Thread.sleep(2500);
			this.consoleIsCutOff.set(false);
			await().until(() -> console.getBean(NodeHeartbeat.class).lastError() == null);

			assertThat(state(console, id)).as("the worker has not reported yet").isEqualTo(ExecutionState.RUNNING);
			assertThat(recover(console, id).allowed()).isFalse();
			assertThat(state(console, LOST_LONG_AGO)).isEqualTo(ExecutionState.STUCK);
			assertThat(recover(console, LOST_LONG_AGO).allowed()).isTrue();

			this.workerIsCutOff.set(false);
			await().until(() -> worker.getBean(NodeHeartbeat.class).lastError() == null);
			worker.getBean(NodeHeartbeat.class).stop();
			await().atMost(Duration.ofSeconds(10)).until(() -> state(console, id) == ExecutionState.STUCK);
		}));
	}

	private long startJob(ApplicationContext worker) throws Exception {
		Thread thread = new Thread(() -> {
			try {
				worker.getBean(JobOperator.class).start(worker.getBean(Job.class), new JobParameters());
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
		});
		thread.setDaemon(true);
		thread.start();
		NodeRepository nodes = worker.getBean(NodeRepository.class);
		await().atMost(Duration.ofSeconds(10)).until(() -> nodes.findNodeId(1).isPresent());
		return 1;
	}

	private void loseAnotherNode() {
		this.jdbc.update("INSERT INTO BATCHHARBOR_NODE VALUES ('lost', 'app-3', now() AT TIME ZONE 'UTC', "
				+ "now() AT TIME ZONE 'UTC' - INTERVAL '1' HOUR)");
		this.jdbc.update("INSERT INTO BATCH_JOB_EXECUTION (JOB_EXECUTION_ID, VERSION, JOB_INSTANCE_ID, CREATE_TIME, "
				+ "START_TIME, STATUS) SELECT ?, 0, JOB_INSTANCE_ID, CREATE_TIME, START_TIME, 'STARTED' "
				+ "FROM BATCH_JOB_EXECUTION", LOST_LONG_AGO);
		this.jdbc.update("INSERT INTO BATCHHARBOR_EXECUTION_NODE (JOB_EXECUTION_ID, NODE_ID) VALUES (?, 'lost')",
				LOST_LONG_AGO);
	}

	private static ExecutionDetails load(ApplicationContext console, long id) {
		return console.getBean(ExecutionQueryRepository.class).findExecution(id).orElseThrow();
	}

	private static ExecutionState state(ApplicationContext console, long id) {
		return load(console, id).summary().state();
	}

	private static ActionDecision recover(ApplicationContext console, long id) {
		return console.getBean(ActionService.class)
			.decisions(load(console, id))
			.stream()
			.filter((it) -> it.type() == ActionType.RECOVER)
			.findFirst()
			.orElseThrow();
	}

	private ApplicationContextRunner application(AtomicBoolean isCutOff) {
		// In a DelegatingDataSource the heartbeat would find the pool and open its own connection.
		DataSource database = new AbstractDataSource() {
			@Override
			public Connection getConnection() throws SQLException {
				if (isCutOff.get()) {
					throw new SQLTransientConnectionException("connection refused");
				}
				return NodesAfterAnOutageTests.this.pool.getConnection();
			}

			@Override
			public Connection getConnection(String username, String password) throws SQLException {
				return getConnection();
			}
		};
		return new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(DataSourceTransactionManagerAutoConfiguration.class,
					BatchAutoConfiguration.class, BatchJdbcAutoConfiguration.class, BatchHarborAutoConfiguration.class))
			.withPropertyValues("spring.batch.job.enabled=false", "batchharbor.schema.initialize=true",
					"batchharbor.heartbeat.interval=200ms", "batchharbor.heartbeat.stale-after=2s")
			.withBean(DataSource.class, () -> database)
			.withUserConfiguration(LongJob.class);
	}

	static class LongJob {

		static final CountDownLatch end = new CountDownLatch(1);

		@Bean
		Job job(JobRepository jobRepository) {
			return new JobBuilder("job", jobRepository).start(new StepBuilder("step", jobRepository)
				.tasklet((contribution, context) -> {
					end.await();
					return RepeatStatus.FINISHED;
				})
				.build()).build();
		}

	}

}
