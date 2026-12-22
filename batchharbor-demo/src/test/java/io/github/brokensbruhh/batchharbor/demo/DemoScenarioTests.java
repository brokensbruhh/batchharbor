package io.github.brokensbruhh.batchharbor.demo;

import java.io.IOException;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

import io.github.brokensbruhh.batchharbor.action.ActionRecord;
import io.github.brokensbruhh.batchharbor.action.ActionRequest;
import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.ActionStatus;
import io.github.brokensbruhh.batchharbor.action.ActionType;
import io.github.brokensbruhh.batchharbor.node.NodeLiveness;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionDetails;
import io.github.brokensbruhh.batchharbor.query.ExecutionFilter;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.server.ResponseStatusException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

/**
 * Starts both demo nodes at once, as Compose does, and plays the incident from the README.
 */
@SpringBootTest(properties = { "spring.batch.jdbc.initialize-schema=never", "spring.sql.init.mode=never",
		"batchharbor.schema.initialize=false", "batchharbor.heartbeat.interval=500ms",
		"batchharbor.heartbeat.stale-after=4s", "demo.import.chunk-size=100" })
class DemoScenarioTests {

	private static final Duration TIMEOUT = Duration.ofSeconds(50);

	private static final Duration STALE_AFTER = Duration.ofSeconds(4);

	private static EmbeddedPostgres postgres;

	private static WorkerJvm mainNode;

	private static WorkerJvm crashingNode;

	@Autowired
	private DemoPage demoPage;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private ExecutionQueryRepository queries;

	@Autowired
	private NodeRepository nodeRepository;

	@Autowired
	private ActionService actions;

	@Autowired
	private JobRepository jobRepository;

	@DynamicPropertySource
	static void startDemo(DynamicPropertyRegistry registry) throws IOException {
		postgres = EmbeddedPostgres.start();
		List<String> database = List.of("--spring.datasource.url=" + postgres.getJdbcUrl("postgres", "postgres"),
				"--spring.datasource.username=postgres", "--spring.datasource.password=postgres",
				"--batchharbor.heartbeat.interval=500ms", "--demo.report-delay-ms=300");
		mainNode = WorkerJvm.start("demo-main", concat(database, "--demo.scenario=main"));
		crashingNode = WorkerJvm.start("demo-crash",
				concat(database, "--demo.scenario=crash", "--demo.crash-at-order=25"));
		registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
		registry.add("spring.datasource.username", () -> "postgres");
		registry.add("spring.datasource.password", () -> "postgres");
	}

	private static List<String> concat(List<String> first, String... second) {
		return Stream.concat(first.stream(), Stream.of(second)).toList();
	}

	@AfterAll
	static void stopDemo() throws IOException {
		mainNode.close();
		crashingNode.close();
		postgres.close();
	}

	@Test
	void showsEveryStatusAndTheIncidentCanBeResolved() throws Exception {
		assertThat(crashingNode.awaitExit(TIMEOUT)).isTrue();
		assertThat(crashingNode.exitCode()).isEqualTo(SettleOrdersJob.CRASH_EXIT_CODE);
		await().atMost(TIMEOUT)
			.ignoreExceptions()
			.untilAsserted(() -> assertThat(statuses()).containsExactlyInAnyOrder("buildReports STARTED 1",
					"buildReports STOPPED 1", "cleanup COMPLETED 3", "importPayments ABANDONED 1",
					"importPayments FAILED 1", "settleOrders STARTED 1", "syncCatalog FAILED 1"));
		assertThat(this.jdbc.queryForList("SELECT STATUS || ' ' || COUNT(*) FROM BATCH_STEP_EXECUTION "
				+ "WHERE STEP_NAME LIKE 'syncSupplier:%' GROUP BY STATUS", String.class))
			.containsExactlyInAnyOrder("COMPLETED 7", "FAILED 1");

		assertThat(this.queries.countByState(Instant.now().minus(Duration.ofDays(1))))
			.containsEntry(ExecutionState.COMPLETED, 3L)
			.containsEntry(ExecutionState.FAILED, 2L)
			.containsEntry(ExecutionState.ABANDONED, 1L)
			.containsEntry(ExecutionState.STOPPED, 1L);
		ExecutionSummary running = this.queries.findExecutions(ExecutionFilter.ofStates(ExecutionState.RUNNING), null, 10)
			.items()
			.stream()
			.filter((it) -> it.jobName().equals("buildReports"))
			.findFirst()
			.orElseThrow();
		assertThat(running.startedAt()).isCloseTo(Instant.now(), within(2, ChronoUnit.MINUTES));
		assertThat(running.duration()).isBetween(Duration.ZERO, Duration.ofMinutes(2));

		long failedImport = lastExecution("importPayments", "FAILED");
		ExecutionDetails importDetails = this.queries.findExecution(failedImport).orElseThrow();
		assertThat(importDetails.failureCause()).contains("has no IBAN");
		assertThat(importDetails.exitMessage()).doesNotContain("has no IBAN");
		assertThat(importDetails.parameters()).extracting(ExecutionDetails.Parameter::name)
			.containsExactly("batch", "delayMs", "total");
		assertThat(importDetails.steps()).extracting(ExecutionDetails.Step::name)
			.containsExactly("checkFile", "savePayments");
		assertThat(importDetails.steps().get(1).writeCount()).isEqualTo(31_100);
		assertThat(this.nodeRepository.findFailureCause(failedImport)).get()
			.asString()
			.contains("Payment 31200")
			.contains("has no IBAN");
		assertThat(this.nodeRepository.findFailureCause(lastExecution("syncCatalog", "FAILED"))).get()
			.asString()
			.contains("Supplier 5 answered 503");
		assertThat(this.nodeRepository.findFailureCause(lastExecution("buildReports", "STOPPED"))).isEmpty();
		assertThat(paymentsOfToday()).isEqualTo(31_100);
		MockHttpServletRequest request = new MockHttpServletRequest();
		assertThatExceptionOfType(ResponseStatusException.class).as("a viewer changes nothing")
			.isThrownBy(() -> this.demoPage.fixPayments(request));
		request.addUserRole("BATCHHARBOR_OPERATOR");
		this.demoPage.fixPayments(request);
		JobExecution fixedImport = restart(failedImport);
		assertThat(fixedImport.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(fixedImport.getStepExecutions()).extracting(StepExecution::getStepName)
			.containsExactly("savePayments");
		assertThat(paymentsOfToday()).isEqualTo(40_000);
		assertThat(this.queries.findExecution(fixedImport.getId()).orElseThrow().attempts())
			.extracting(ExecutionSummary::id)
			.containsExactly(fixedImport.getId(), failedImport);

		long stuck = lastExecution("settleOrders", "STARTED");
		await().atMost(TIMEOUT).until(() -> this.nodeRepository.liveness(stuck, STALE_AFTER) == NodeLiveness.DEAD);
		assertThat(this.queries.findExecutions(ExecutionFilter.ofStates(ExecutionState.STUCK), null, 10).items())
			.extracting(ExecutionSummary::id)
			.containsExactly(stuck);
		assertThat(this.nodeRepository.liveness(lastExecution("buildReports", "STARTED"), STALE_AFTER))
			.isEqualTo(NodeLiveness.ALIVE);
		act(ActionType.RECOVER, stuck);
		assertThat(restart(stuck).getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(this.jdbc.queryForObject("SELECT COUNT(*) FROM DEMO_SETTLED_ORDER", Integer.class)).isEqualTo(60);
	}

	private JobExecution restart(long id) {
		long newId = act(ActionType.RESTART, id);
		await().atMost(TIMEOUT).until(() -> !this.jobRepository.getJobExecution(newId).isRunning());
		return this.jobRepository.getJobExecution(newId);
	}

	private Long act(ActionType type, long id) {
		ActionRecord result = this.actions
			.execute(new ActionRequest(UUID.randomUUID().toString(), id, type, "test", null, null));
		assertThat(result.status()).isEqualTo(ActionStatus.SUCCEEDED);
		return result.newExecutionId();
	}

	private List<String> statuses() {
		return this.jdbc.queryForList("SELECT i.JOB_NAME || ' ' || e.STATUS || ' ' || COUNT(*) "
				+ "FROM BATCH_JOB_EXECUTION e JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID "
				+ "GROUP BY i.JOB_NAME, e.STATUS", String.class);
	}

	private long lastExecution(String job, String status) {
		return this.jdbc.queryForObject("SELECT MAX(e.JOB_EXECUTION_ID) FROM BATCH_JOB_EXECUTION e "
				+ "JOIN BATCH_JOB_INSTANCE i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID "
				+ "WHERE i.JOB_NAME = ? AND e.STATUS = ?", Long.class, job, status);
	}

	private int paymentsOfToday() {
		return this.jdbc.queryForObject("SELECT COUNT(*) FROM DEMO_PAYMENT WHERE BATCH_NAME = "
				+ "(SELECT MAX(BATCH_NAME) FROM DEMO_PAYMENT)", Integer.class);
	}

}
