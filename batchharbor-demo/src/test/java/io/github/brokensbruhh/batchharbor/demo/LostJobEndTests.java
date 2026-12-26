package io.github.brokensbruhh.batchharbor.demo;

import java.io.IOException;
import java.time.Duration;
import java.util.UUID;

import io.github.brokensbruhh.batchharbor.action.ActionRecord;
import io.github.brokensbruhh.batchharbor.action.ActionRequest;
import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.ActionStatus;
import io.github.brokensbruhh.batchharbor.action.ActionType;
import io.github.brokensbruhh.batchharbor.node.JobStarts;
import io.github.brokensbruhh.batchharbor.node.NodeLiveness;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatException;
import static org.awaitility.Awaitility.await;

/**
 * The job ends, but Spring Batch cannot save that, and its node stays alive.
 */
class LostJobEndTests {

	private static final Duration TIMEOUT = Duration.ofSeconds(30);

	private static EmbeddedPostgres postgres;

	private static JdbcTemplate admin;

	private static ConfigurableApplicationContext application;

	@BeforeAll
	static void start() throws IOException {
		postgres = EmbeddedPostgres.start();
		admin = new JdbcTemplate(postgres.getPostgresDatabase());
		admin.execute("CREATE DATABASE app");
		application = new SpringApplicationBuilder(DemoApplication.class).web(WebApplicationType.NONE)
			.run("--spring.datasource.username=postgres", "--spring.datasource.password=postgres",
					"--spring.datasource.url=" + postgres.getJdbcUrl("postgres", "app"),
					"--spring.datasource.hikari.connection-timeout=500", "--batchharbor.heartbeat.interval=500ms",
					"--batchharbor.heartbeat.stale-after=2s");
	}

	@AfterAll
	static void stop() throws IOException {
		if (application != null) {
			application.close();
		}
		postgres.close();
	}

	@AfterEach
	void resetProbe() {
		ProbeJob.reset();
	}

	@Test
	void databaseIsAwayWhenTheJobEnds() {
		ProbeJob.work = () -> {
			admin.execute("ALTER DATABASE app ALLOW_CONNECTIONS false");
			admin.queryForList("SELECT pg_terminate_backend(pid) FROM pg_stat_activity WHERE datname = 'app'");
		};
		assertThatException().isThrownBy(LostJobEndTests::launch);
		admin.execute("ALTER DATABASE app ALLOW_CONNECTIONS true");

		recoverAndRestart();
	}

	/** PostgreSQL does not store this character, and Spring Batch saves the text with the status. */
	@Test
	void databaseRejectsTheTextOfTheError() {
		ProbeJob.work = () -> {
			throw new IllegalStateException("Parsing error, input=[a\u0000b]");
		};
		assertThatException().isThrownBy(LostJobEndTests::launch);

		recoverAndRestart();
	}

	private static void launch() throws Exception {
		application.getBean(JobOperator.class)
			.start(application.getBean("probe", Job.class),
					new JobParametersBuilder().addString("id", UUID.randomUUID().toString()).toJobParameters());
	}

	private static void recoverAndRestart() {
		ProbeJob.reset();
		ExecutionQueryRepository queries = application.getBean(ExecutionQueryRepository.class);
		NodeRepository nodes = application.getBean(NodeRepository.class);
		JdbcTemplate jdbc = application.getBean(JdbcTemplate.class);
		await().atMost(TIMEOUT).ignoreExceptions().until(() -> jdbc.queryForObject("SELECT 1", Integer.class) == 1);
		long id = jdbc.queryForObject("SELECT MAX(JOB_EXECUTION_ID) FROM BATCH_JOB_EXECUTION", Long.class);
		// The node may look dead for a moment, so the state alone is not enough.
		await().atMost(TIMEOUT).until(() -> queries.findExecution(id).orElseThrow().summary().endedAt() != null);
		assertThat(queries.countStuck()).isEqualTo(1);
		await().atMost(TIMEOUT).until(() -> nodes.liveness(id, Duration.ofSeconds(2)) == NodeLiveness.ALIVE);
		assertThat(application.getBean(JobStarts.class).running()).isEmpty();

		assertThat(act(id, ActionType.RECOVER).status()).isEqualTo(ActionStatus.SUCCEEDED);
		long next = act(id, ActionType.RESTART).newExecutionId();

		await().atMost(TIMEOUT)
			.until(() -> queries.findExecution(next).orElseThrow().summary().state() == ExecutionState.COMPLETED);
		assertThat(queries.countStuck()).isZero();
	}

	/** Without a confirmation: there is nothing to warn about. */
	private static ActionRecord act(long id, ActionType type) {
		return application.getBean(ActionService.class)
			.execute(new ActionRequest(UUID.randomUUID().toString(), id, type, "test", null, null));
	}

}
