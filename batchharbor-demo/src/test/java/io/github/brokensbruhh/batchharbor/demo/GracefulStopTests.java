package io.github.brokensbruhh.batchharbor.demo;

import java.io.IOException;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import io.github.brokensbruhh.batchharbor.action.ActionRequest;
import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.ActionType;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobExecutionAlreadyRunningException;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.launch.JobRestartException;
import org.springframework.batch.core.launch.support.JobExecutionShutdownHook;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

/**
 * Shuts whole applications down while a job is running. The job runs in a thread that nobody
 * waits for, like a job started at the startup of the application.
 */
class GracefulStopTests {

	private static final Duration TIMEOUT = Duration.ofSeconds(30);

	private static EmbeddedPostgres postgres;

	private static JdbcTemplate jdbc;

	@BeforeAll
	static void startPostgres() throws IOException {
		postgres = EmbeddedPostgres.start();
		jdbc = new JdbcTemplate(postgres.getPostgresDatabase());
		start(false).close();
		jdbc.execute("CREATE TABLE TEST_BANK_CALL (BATCH_NAME VARCHAR(64), PAYMENT_NO BIGINT)");
	}

	@AfterAll
	static void stopPostgres() throws IOException {
		postgres.close();
	}

	/** Documents the problem: the most common way for a job to get stuck is a usual deployment. */
	@Test
	void withoutItTheJobStaysStartedForever() {
		ConfigurableApplicationContext application = start(false);
		startImport(application, "killed", 1000);
		awaitPayments("killed", 20);

		application.close();

		assertThat(status("killed")).isIn("STARTED", "UNKNOWN");
	}

	/**
	 * The JVM runs the shutdown hook of Spring Batch and the one of Spring Boot at the same time. The
	 * first saves the stopped job and then its step, the second closes the connection pool. The lock
	 * makes the pool close between these two updates.
	 */
	@Test
	void hookOfSpringBatchMayLeaveTheStepStarted() throws Exception {
		ConfigurableApplicationContext application = start(false);
		startJob(application, "importPayments", "hook", 100, 1000);
		await().atMost(TIMEOUT).ignoreExceptions().until(() -> savePaymentsStatus("hook").equals("STARTED"));
		Thread hook = new JobExecutionShutdownHook(jobExecution(application, "hook"),
				application.getBean(JobOperator.class));

		try (Connection connection = postgres.getPostgresDatabase().getConnection();
				Statement statement = connection.createStatement()) {
			connection.setAutoCommit(false);
			statement.execute("SELECT * FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = " + execution("hook")
					+ " FOR UPDATE");
			hook.start();
			await().atMost(TIMEOUT).until(() -> status("hook").equals("STOPPED"));
			application.close();
		}
		hook.join();

		assertThat(status("hook")).isEqualTo("STOPPED");
		assertThat(savePaymentsStatus("hook")).isEqualTo("STARTED");
		try (ConfigurableApplicationContext next = start(false)) {
			JobExecution stopped = jobExecution(next, "hook");
			assertThatExceptionOfType(JobRestartException.class)
				.isThrownBy(() -> next.getBean(JobOperator.class).restart(stopped))
				.withCauseInstanceOf(JobExecutionAlreadyRunningException.class);
		}
	}

	@Test
	void jobStopsAndContinuesInTheNextApplication() {
		ConfigurableApplicationContext application = start(true);
		startImport(application, "stopped", 100);
		awaitPayments("stopped", 20);

		application.close();

		assertThat(status("stopped")).isEqualTo("STOPPED");
		assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM BATCHHARBOR_EXECUTION_NODE WHERE JOB_EXECUTION_ID = ? "
				+ "AND FINISHED_AT IS NOT NULL", Integer.class, execution("stopped")))
			.as("the application waited for the end")
			.isEqualTo(1);
		assertThat(payments("stopped")).isLessThan(100);
		assertThat(journal("stopped")).containsExactly(Map.of("user_name", "BatchHarbor", "action_type", "STOP", "status",
				"SUCCEEDED", "reason", "The application is shutting down"));

		try (ConfigurableApplicationContext next = start(false)) {
			restart(next, execution("stopped"));
			await().atMost(TIMEOUT).until(() -> status("stopped").equals("COMPLETED"));
			assertThat(payments("stopped")).isEqualTo(100);
		}
	}

	@Test
	void jobRestartedFromTheConsoleIsStoppedWithoutAnySettings() {
		ConfigurableApplicationContext application = start(true);
		startImport(application, "restarted", 200);
		awaitPayments("restarted", 20);
		application.close();
		int before = payments("restarted");
		application = start(false);
		restart(application, execution("restarted"));
		awaitPayments("restarted", before + 20);

		application.close();

		assertThat(status("restarted")).isEqualTo("STOPPED");
		assertThat(payments("restarted")).isLessThan(200);
	}

	/** A tasklet cannot be interrupted. The application must not wait for it forever. */
	@Test
	void jobThatDoesNotStopDelaysTheShutdownOnlyUntilTheTimeout() {
		ConfigurableApplicationContext application = start(true, "--batchharbor.shutdown.timeout=2s");
		startJob(application, "callBank", "deaf", 600, 30);
		await().atMost(TIMEOUT)
			.until(() -> jdbc.queryForObject("SELECT COUNT(*) FROM TEST_BANK_CALL", Integer.class) > 2);
		long start = System.nanoTime();

		application.close();

		assertThat(Duration.ofNanos(System.nanoTime() - start)).isBetween(Duration.ofSeconds(2), Duration.ofSeconds(10));
		assertThat(status("deaf")).as("not stuck: it can be restarted without recovery").isEqualTo("STOPPED");
	}

	private static ConfigurableApplicationContext start(boolean stopJobs, String... arguments) {
		List<String> all = new ArrayList<>(List.of("--spring.datasource.username=postgres",
				"--spring.datasource.password=postgres",
				"--spring.datasource.url=" + postgres.getJdbcUrl("postgres", "postgres"), "--demo.import.chunk-size=10",
				"--batchharbor.shutdown.stop-jobs=" + stopJobs));
		all.addAll(List.of(arguments));
		return new SpringApplicationBuilder(DemoApplication.class).web(WebApplicationType.NONE)
			.run(all.toArray(String[]::new));
	}

	private static void startImport(ConfigurableApplicationContext application, String batch, long total) {
		startJob(application, "importPayments", batch, total, 30);
	}

	private static void startJob(ConfigurableApplicationContext application, String job, String batch, long total,
			long delayMs) {
		JobParameters parameters = new JobParametersBuilder().addString("batch", batch)
			.addLong("total", total)
			.addLong("delayMs", delayMs)
			.toJobParameters();
		JobOperator operator = application.getBean(JobOperator.class);
		Job bean = application.getBean(job, Job.class);
		Thread thread = new Thread(() -> {
			try {
				operator.start(bean, parameters);
			}
			catch (Exception ex) {
				// Expected when the application disappears under a running job.
			}
		});
		thread.setDaemon(true);
		thread.start();
	}

	private static void restart(ConfigurableApplicationContext application, long id) {
		application.getBean(ActionService.class)
			.execute(new ActionRequest(UUID.randomUUID().toString(), id, ActionType.RESTART, "test", null, null));
	}

	private static void awaitPayments(String batch, int count) {
		await().atMost(TIMEOUT).until(() -> payments(batch) >= count);
	}

	private static int payments(String batch) {
		return jdbc.queryForObject("SELECT COUNT(*) FROM DEMO_PAYMENT WHERE BATCH_NAME = ?", Integer.class, batch);
	}

	private static long execution(String batch) {
		return jdbc.queryForObject("SELECT MAX(JOB_EXECUTION_ID) FROM BATCH_JOB_EXECUTION_PARAMS "
				+ "WHERE PARAMETER_NAME = 'batch' AND PARAMETER_VALUE = ?", Long.class, batch);
	}

	private static JobExecution jobExecution(ConfigurableApplicationContext application, String batch) {
		return application.getBean(JobRepository.class).getJobExecution(execution(batch));
	}

	private static String savePaymentsStatus(String batch) {
		return jdbc.queryForObject("SELECT STATUS FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = ? "
				+ "AND STEP_NAME = 'savePayments'", String.class, execution(batch));
	}

	private static String status(String batch) {
		return jdbc.queryForObject("SELECT STATUS FROM BATCH_JOB_EXECUTION WHERE JOB_EXECUTION_ID = ?", String.class,
				execution(batch));
	}

	private static List<Map<String, Object>> journal(String batch) {
		return jdbc.queryForList(
				"SELECT USER_NAME, ACTION_TYPE, STATUS, REASON FROM BATCHHARBOR_AUDIT WHERE JOB_EXECUTION_ID = ?",
				execution(batch));
	}

}
