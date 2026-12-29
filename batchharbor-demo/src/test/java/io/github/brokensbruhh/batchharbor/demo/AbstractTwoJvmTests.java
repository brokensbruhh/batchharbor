package io.github.brokensbruhh.batchharbor.demo;

import java.time.Duration;
import java.util.List;
import java.util.UUID;

import io.github.brokensbruhh.batchharbor.action.ActionRecord;
import io.github.brokensbruhh.batchharbor.action.ActionRejectedException;
import io.github.brokensbruhh.batchharbor.action.ActionRequest;
import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.ActionStatus;
import io.github.brokensbruhh.batchharbor.action.ActionType;
import io.github.brokensbruhh.batchharbor.action.ConfirmationRequiredException;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeLiveness;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;

/**
 * Checks the riskiest assumptions of BatchHarbor with a real second JVM. This JVM plays the
 * node with the console, {@link WorkerJvm} plays the node that runs the job.
 */
@SpringBootTest(properties = { "spring.batch.job.enabled=false", "batchharbor.heartbeat.interval=500ms",
		"batchharbor.heartbeat.stale-after=4s",
		"demo.import.chunk-size=10" })
abstract class AbstractTwoJvmTests {

	private static final Duration TIMEOUT = Duration.ofSeconds(40);

	private static final Duration STALE_AFTER = Duration.ofSeconds(4);

	@Autowired
	private Environment environment;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private JobRepository jobRepository;

	@Autowired
	private JobOperator jobOperator;

	@Autowired
	private ActionService actions;

	@Autowired
	private NodeRepository nodeRepository;

	@Autowired
	private NodeHeartbeat heartbeat;

	@BeforeEach
	void createBankTable() {
		this.jdbc.execute("CREATE TABLE IF NOT EXISTS TEST_BANK_CALL (BATCH_NAME VARCHAR(64), PAYMENT_NO BIGINT)");
		this.jdbc.execute(
				"CREATE TABLE IF NOT EXISTS TEST_ITEM (BATCH_NAME VARCHAR(64), PARTITION_NO INT, ITEM_NO BIGINT)");
	}

	@Test
	void stopFromAnotherJvmStopsTheJobAndRestartContinuesHere() throws Exception {
		int total = 60;
		try (WorkerJvm worker = startWorker("stop", total, 100)) {
			long id = awaitProgress("stop", 20);
			assertThat(this.nodeRepository.findNodeId(id)).isPresent().get().isNotEqualTo(this.heartbeat.nodeId());

			stop(id);

			JobExecution stopped = execution(id);
			assertThat(stopped.getStatus()).as("STOPPED is written before the job really stops")
				.isEqualTo(BatchStatus.STOPPED);
			assertThat(stopped.getEndTime()).isNotNull();
			assertThat(this.nodeRepository.isFinished(id)).isFalse();
			assertThatExceptionOfType(ActionRejectedException.class).isThrownBy(() -> restart(id));

			assertThat(worker.awaitExit(TIMEOUT)).isTrue();
			assertThat(this.nodeRepository.isFinished(id)).isTrue();
			assertThat(execution(id).getStatus()).isEqualTo(BatchStatus.STOPPED);
			assertThat(payments("stop")).isBetween(20, total - 1);

			long startedAt = System.nanoTime();
			long newId = act(ActionType.RESTART, id, null);
			assertThat(Duration.ofNanos(System.nanoTime() - startedAt)).isLessThan(Duration.ofSeconds(1));
			assertThat(execution(newId).getStatus()).as("does not wait for the end of the job")
				.isEqualTo(BatchStatus.STARTED);

			JobExecution restarted = awaitEnd(newId);
			assertThat(restarted.getStatus()).isEqualTo(BatchStatus.COMPLETED);
			assertThat(restarted.getId()).isNotEqualTo(id);
			assertThat(this.nodeRepository.findNodeId(restarted.getId())).contains(this.heartbeat.nodeId());
			assertThat(payments("stop")).isEqualTo(total);
		}
	}

	/**
	 * Documents why {@link ActionService} checks the node. Here the primary key of
	 * DEMO_PAYMENT catches the duplicate; a mail or an HTTP call would be sent twice.
	 */
	@Test
	void springBatchItselfRestartsAStoppedJobWhoseLastChunkIsStillRunning() throws Exception {
		// A chunk takes three seconds, so the restart is in time even on a busy machine.
		try (WorkerJvm worker = startWorker("early", 60, 300)) {
			long id = awaitProgress("early", 20);
			this.jobOperator.stop(execution(id));

			JobExecution restarted = this.jobOperator.restart(execution(id));

			assertThat(worker.awaitExit(TIMEOUT)).isTrue();
			assertThat(restarted.getStatus()).isEqualTo(BatchStatus.FAILED);
			assertThat(restarted.getAllFailureExceptions()).singleElement()
				.satisfies((failure) -> assertThat(failure).hasStackTraceContaining("DuplicateKeyException"));
		}
	}

	@Test
	void crashedJobIsRecoveredOnlyAfterItsNodeIsDeadAndLosesNothing() throws Exception {
		int total = 100;
		try (WorkerJvm worker = startWorker("crash", total, 30)) {
			long id = awaitProgress("crash", 20);
			worker.crash();

			assertThat(execution(id).getStatus()).as("Spring Batch does not notice the crash")
				.isEqualTo(BatchStatus.STARTED);
			assertThatExceptionOfType(ActionRejectedException.class)
				.isThrownBy(() -> act(ActionType.RECOVER, id, null));

			await().atMost(TIMEOUT).until(() -> this.nodeRepository.liveness(id, STALE_AFTER) == NodeLiveness.DEAD);
			assertThat(execution(id).getStatus()).isEqualTo(BatchStatus.STARTED);
			assertThatExceptionOfType(ActionRejectedException.class).as("Spring Batch cannot restart it without recovery")
				.isThrownBy(() -> restart(id));
			act(ActionType.RECOVER, id, null);
			assertThat(execution(id).getStatus()).isEqualTo(BatchStatus.FAILED);

			JobExecution restarted = restart(id);
			assertThat(restarted.getStatus()).isEqualTo(BatchStatus.COMPLETED);
			assertThat(payments("crash")).isEqualTo(total);
		}
	}

	@Test
	void recoveryOfALiveJobIsRefusedAndDoesNotDisturbIt() throws Exception {
		int total = 150;
		try (WorkerJvm worker = startWorker("live", total, 30)) {
			long id = awaitProgress("live", 20);
			assertThat(this.nodeRepository.liveness(id, STALE_AFTER)).isEqualTo(NodeLiveness.ALIVE);
			assertThatExceptionOfType(ActionRejectedException.class)
				.isThrownBy(() -> act(ActionType.RECOVER, id, null));

			this.jdbc.update("DELETE FROM BATCHHARBOR_EXECUTION_NODE WHERE JOB_EXECUTION_ID = ?", id);
			assertThat(this.nodeRepository.liveness(id, STALE_AFTER)).isEqualTo(NodeLiveness.UNKNOWN);
			assertThatExceptionOfType(ActionRejectedException.class)
				.isThrownBy(() -> act(ActionType.RECOVER, id, null));

			assertThat(worker.awaitExit(TIMEOUT)).isTrue();
			assertThat(execution(id).getStatus()).isEqualTo(BatchStatus.COMPLETED);
			assertThat(payments("live")).isEqualTo(total);
		}
	}

	/** The execution is already STOPPED, but its step never ended. */
	@Test
	void stoppedJobWhoseNodeDiesInTheLastChunkCanBeRecovered() throws Exception {
		int total = 60;
		try (WorkerJvm worker = startWorker("stop-crash", total, 100)) {
			long id = awaitProgress("stop-crash", 20);
			stop(id);
			worker.crash();

			assertThat(execution(id).getStatus()).isEqualTo(BatchStatus.STOPPED);
			assertThatExceptionOfType(ActionRejectedException.class).isThrownBy(() -> act(ActionType.RECOVER, id, null))
				.withMessageContaining("alive");
			await().atMost(TIMEOUT).until(() -> this.nodeRepository.liveness(id, STALE_AFTER) == NodeLiveness.DEAD);
			assertThatExceptionOfType(ActionRejectedException.class).isThrownBy(() -> restart(id))
				.withMessageContaining("Recover it first");

			act(ActionType.RECOVER, id, null);
			assertThat(restart(id).getStatus()).isEqualTo(BatchStatus.COMPLETED);
			assertThat(payments("stop-crash")).isEqualTo(total);
		}
	}

	/**
	 * Documents why {@link ActionService} exists. The healthy job is killed by a version
	 * conflict and ends up UNKNOWN, which Spring Batch refuses to restart.
	 */
	@Test
	void springBatchItselfBreaksALiveJobOnRecover() throws Exception {
		int total = 60;
		try (WorkerJvm worker = startWorker("raw", total, 100)) {
			long id = awaitProgress("raw", 20);

			assertThat(this.jobOperator.recover(execution(id)).getStatus()).isEqualTo(BatchStatus.FAILED);

			assertThat(worker.awaitExit(TIMEOUT)).isTrue();
			assertThat(payments("raw")).isLessThan(total);
			assertThat(execution(id).getStatus()).isEqualTo(BatchStatus.UNKNOWN);
		}
	}

	/**
	 * A tasklet has no chunk boundary, so a stop request does not interrupt it: all the work
	 * is done, but the execution stays STOPPED and a restart does everything again.
	 */
	@Test
	void stopDoesNotInterruptATaskletAndRestartRepeatsIt() throws Exception {
		int total = 30;
		try (WorkerJvm worker = startWorker("callBank", "tasklet-stop", total, 100)) {
			long id = awaitBankCalls("tasklet-stop", 5);

			stop(id);

			assertThat(execution(id).getStatus()).isEqualTo(BatchStatus.STOPPED);
			assertThatExceptionOfType(ActionRejectedException.class).isThrownBy(() -> restart(id));
			assertThat(worker.awaitExit(TIMEOUT)).isTrue();
			assertThat(bankCalls("tasklet-stop")).isEqualTo(total);
			assertThat(execution(id).getStatus()).isEqualTo(BatchStatus.STOPPED);

			assertThatExceptionOfType(ConfirmationRequiredException.class).isThrownBy(() -> restart(id))
				.withMessageContaining("callBankStep");
			awaitEnd(act(ActionType.RESTART, id, "callBank"));
			assertThat(bankCalls("tasklet-stop")).isEqualTo(2 * total);
		}
	}

	/** The dead node may have made some of the calls, so the operator has to decide. */
	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void restartOfATaskletNeedsConfirmationAfterACrash(boolean stoppedBefore) throws Exception {
		int total = 30;
		String batch = "tasklet-crash-" + stoppedBefore;
		try (WorkerJvm worker = startWorker("callBank", batch, total, 100)) {
			long id = awaitBankCalls(batch, 5);
			if (stoppedBefore) {
				stop(id);
			}
			worker.crash();
			await().atMost(TIMEOUT).until(() -> this.nodeRepository.liveness(id, STALE_AFTER) == NodeLiveness.DEAD);
			act(ActionType.RECOVER, id, null);
			int done = bankCalls(batch);

			assertThatExceptionOfType(ConfirmationRequiredException.class).isThrownBy(() -> restart(id))
				.withMessageContaining("callBankStep");

			awaitEnd(act(ActionType.RESTART, id, "callBank"));
			assertThat(bankCalls(batch)).isEqualTo(done + total);
		}
	}

	/** The worst case that {@link ActionService} prevents: both nodes call the bank. */
	@Test
	void springBatchItselfRunsALiveTaskletTwiceAfterRecover() throws Exception {
		int total = 30;
		try (WorkerJvm worker = startWorker("callBank", "tasklet-recover", total, 100)) {
			long id = awaitBankCalls("tasklet-recover", 5);
			assertThatExceptionOfType(ActionRejectedException.class).isThrownBy(() -> act(ActionType.RECOVER, id, null));

			this.jobOperator.recover(execution(id));
			this.jobOperator.restart(execution(id));

			assertThat(worker.awaitExit(TIMEOUT)).isTrue();
			assertThat(bankCalls("tasklet-recover")).isEqualTo(2 * total);
		}
	}

	@Test
	void stoppedPartitionsContinueWhereTheyStopped() throws Exception {
		int total = 60;
		try (WorkerJvm worker = startWorker("partitionedChunks", "part-stop", total, 50)) {
			long id = awaitFirstPartition("part-stop", total + 30);

			act(ActionType.STOP, id, null);

			assertThat(worker.awaitExit(TIMEOUT)).isTrue();
			assertThat(steps(id)).containsExactlyInAnyOrder("allChunks STOPPED", "chunkWorker:p1 COMPLETED",
					"chunkWorker:p2 STOPPED", "chunkWorker:p3 STOPPED", "chunkWorker:p4 STOPPED");
			assertRestartFinishesThePartitions(id, "part-stop", total);
		}
	}

	@Test
	void partitionsOfACrashedNodeAreRecoveredAndLoseNothing() throws Exception {
		int total = 60;
		try (WorkerJvm worker = startWorker("partitionedChunks", "part-crash", total, 50)) {
			long id = awaitFirstPartition("part-crash", total + 30);
			worker.crash();
			await().atMost(TIMEOUT).until(() -> this.nodeRepository.liveness(id, STALE_AFTER) == NodeLiveness.DEAD);

			act(ActionType.RECOVER, id, null);

			assertThat(steps(id)).containsExactlyInAnyOrder("allChunks FAILED", "chunkWorker:p1 COMPLETED",
					"chunkWorker:p2 FAILED", "chunkWorker:p3 FAILED", "chunkWorker:p4 FAILED");
			assertRestartFinishesThePartitions(id, "part-crash", total);
		}
	}

	private void assertRestartFinishesThePartitions(long id, String batch, int total) {
		assertThat(items(batch)).isLessThan(PartitionedJobs.PARTITIONS * total);
		JobExecution restarted = restart(id);
		assertThat(restarted.getStatus()).isEqualTo(BatchStatus.COMPLETED);
		assertThat(steps(restarted.getId())).as("the completed partition does not run again")
			.containsExactlyInAnyOrder("allChunks COMPLETED", "chunkWorker:p2 COMPLETED", "chunkWorker:p3 COMPLETED",
					"chunkWorker:p4 COMPLETED");
		assertThat(items(batch)).as("nothing is lost or repeated")
			.isEqualTo(distinctItems(batch))
			.isEqualTo(PartitionedJobs.PARTITIONS * total);
	}

	@Test
	void restartOfStoppedPartitionsWithoutChunksNeedsConfirmation() throws Exception {
		try (WorkerJvm worker = startWorker("partitionedTasklets", "part-tasklet", 1, 3000)) {
			await().atMost(TIMEOUT)
				.until(() -> this.jdbc.queryForObject("SELECT COUNT(*) FROM BATCH_STEP_EXECUTION "
						+ "WHERE STEP_NAME = 'taskletWorker:p1' AND STATUS = 'COMPLETED'", Integer.class) > 0);
			long id = executionOf("part-tasklet");
			act(ActionType.STOP, id, null);
			assertThat(worker.awaitExit(TIMEOUT)).isTrue();

			assertThatExceptionOfType(ConfirmationRequiredException.class).isThrownBy(() -> restart(id))
				.withMessageContaining("taskletWorker (");
		}
	}

	private List<String> steps(long id) {
		return execution(id).getStepExecutions().stream().map((it) -> it.getStepName() + " " + it.getStatus()).toList();
	}

	/** Its items are saved a moment before the partition is marked as completed. */
	private long awaitFirstPartition(String batch, int count) {
		await().atMost(TIMEOUT).until(() -> items(batch) >= count);
		long id = executionOf(batch);
		await().atMost(TIMEOUT).until(() -> steps(id).contains("chunkWorker:p1 COMPLETED"));
		return id;
	}

	private int items(String batch) {
		return this.jdbc.queryForObject("SELECT COUNT(*) FROM TEST_ITEM WHERE BATCH_NAME = ?", Integer.class, batch);
	}

	private int distinctItems(String batch) {
		return this.jdbc.queryForObject("SELECT COUNT(*) FROM (SELECT DISTINCT PARTITION_NO, ITEM_NO FROM TEST_ITEM "
				+ "WHERE BATCH_NAME = ?) d", Integer.class, batch);
	}

	private void stop(long id) {
		act(ActionType.STOP, id, null);
	}

	private JobExecution restart(long id) {
		return awaitEnd(act(ActionType.RESTART, id, null));
	}

	private Long act(ActionType type, long id, @Nullable String confirmation) {
		ActionRecord result = this.actions
			.execute(new ActionRequest(UUID.randomUUID().toString(), id, type, "test", null, confirmation));
		assertThat(result.status()).isEqualTo(ActionStatus.SUCCEEDED);
		return result.newExecutionId();
	}

	private JobExecution awaitEnd(long id) {
		await().atMost(TIMEOUT).until(() -> !execution(id).isRunning());
		return execution(id);
	}

	private WorkerJvm startWorker(String batch, int total, int delayMs) throws Exception {
		return startWorker("importPayments", batch, total, delayMs);
	}

	private WorkerJvm startWorker(String job, String batch, int total, int delayMs) throws Exception {
		return WorkerJvm.start(getClass().getSimpleName() + "-" + batch, this.environment,
				List.of("--spring.batch.job.enabled=true", "--spring.batch.job.name=" + job, "batch=" + batch,
						"total=" + total + ",java.lang.Long", "delayMs=" + delayMs + ",java.lang.Long",
						"--demo.import.chunk-size=10", "--batchharbor.heartbeat.interval=500ms",
						"--batchharbor.heartbeat.stale-after=4s"));
	}

	private long awaitProgress(String batch, int payments) {
		await().atMost(TIMEOUT).until(() -> payments(batch) >= payments);
		return executionOf(batch);
	}

	private long awaitBankCalls(String batch, int calls) {
		await().atMost(TIMEOUT).until(() -> bankCalls(batch) >= calls);
		return executionOf(batch);
	}

	private long executionOf(String batch) {
		return this.jdbc.queryForObject("SELECT MAX(JOB_EXECUTION_ID) FROM BATCH_JOB_EXECUTION_PARAMS "
				+ "WHERE PARAMETER_NAME = 'batch' AND PARAMETER_VALUE = ?", Long.class, batch);
	}

	private int bankCalls(String batch) {
		return this.jdbc.queryForObject("SELECT COUNT(*) FROM TEST_BANK_CALL WHERE BATCH_NAME = ?", Integer.class,
				batch);
	}

	private JobExecution execution(long id) {
		return this.jobRepository.getJobExecution(id);
	}

	private int payments(String batch) {
		return this.jdbc.queryForObject("SELECT COUNT(*) FROM DEMO_PAYMENT WHERE BATCH_NAME = ?", Integer.class, batch);
	}

}
