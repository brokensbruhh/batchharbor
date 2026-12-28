package io.github.brokensbruhh.batchharbor.demo;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;
import java.util.stream.IntStream;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.action.ActionRecord;
import io.github.brokensbruhh.batchharbor.action.ActionRejectedException;
import io.github.brokensbruhh.batchharbor.action.ActionRequest;
import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.ActionStatus;
import io.github.brokensbruhh.batchharbor.action.ActionType;
import io.github.brokensbruhh.batchharbor.action.AuditRepository;
import io.github.brokensbruhh.batchharbor.action.ConfirmationRequiredException;
import io.github.brokensbruhh.batchharbor.action.GracefulStop;
import io.github.brokensbruhh.batchharbor.action.ExecutionNotFoundException;
import io.github.brokensbruhh.batchharbor.action.JobLookup;
import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.github.brokensbruhh.batchharbor.node.JobStarts;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.mock;

/**
 * Checks the actions in one JVM, where the dangerous moments can be reproduced every time.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
abstract class AbstractActionTests {

	private static final Duration TIMEOUT = Duration.ofSeconds(20);

	@Autowired
	private JobOperator jobOperator;

	@Autowired
	private JobRepository jobRepository;

	@Autowired
	private DataSource dataSource;

	@Autowired
	private DatabaseDialect dialect;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private Job probe;

	@Autowired
	private Job endless;

	@Autowired
	private ActionService actions;

	@Autowired
	private AuditRepository audit;

	@Autowired
	private ExecutionQueryRepository queries;

	@Autowired
	private NodeRepository nodes;

	@Autowired
	private NodeHeartbeat heartbeat;

	@Autowired
	private JobStarts jobStarts;

	@BeforeEach
	@AfterEach
	void resetProbe() {
		ProbeJob.reset();
	}

	/** Documents why there is a lock: the check and the new execution are not one transaction. */
	@Test
	void springBatchItselfRestartsTheSameExecutionTwice() throws Exception {
		long failed = failedExecution();
		CyclicBarrier bothHaveChecked = new CyclicBarrier(2);
		ProbeJob.beforeCreate = () -> waitFor(bothHaveChecked);

		List<BatchStatus> results = together(2,
				() -> this.jobOperator.restart(this.jobRepository.getJobExecution(failed)).getStatus());

		assertThat(results).containsExactly(BatchStatus.COMPLETED, BatchStatus.COMPLETED);
		assertThat(ProbeJob.runs).hasValue(2);
	}

	/** Every caller has its own service, like nodes of a cluster. */
	@Test
	void manyNodesRestartTheSameExecutionOnce() throws Exception {
		long failed = failedExecution();
		ProbeJob.beforeCreate = () -> sleep(200);

		List<String> results = together(8, () -> {
			ActionService node = node(this.jobOperator, 4);
			try {
				return node.execute(restart(failed)).status().name();
			}
			catch (ActionRejectedException ex) {
				return "rejected";
			}
			finally {
				node.destroy();
			}
		});

		assertThat(results).containsOnlyOnce("SUCCEEDED").contains("rejected").doesNotContain("FAILED");
		awaitEndOfLatest(failed);
		assertThat(ProbeJob.runs).hasValue(1);
		assertThat(attempts(failed)).hasSize(2);
	}

	@Test
	void repeatedClickReturnsTheFirstResult() throws Exception {
		long failed = failedExecution();
		ActionRequest click = restart(failed);

		List<ActionRecord> results = together(5, () -> this.actions.execute(click));
		await().atMost(TIMEOUT)
			.until(() -> this.audit.find(click.key()).orElseThrow().status() == ActionStatus.SUCCEEDED);
		ActionRecord later = this.actions.execute(click);

		awaitEndOfLatest(failed);
		assertThat(results).extracting(ActionRecord::id).containsOnly(later.id());
		assertThat(later.newExecutionId()).isEqualTo(attempts(failed).get(0));
		assertThat(ProbeJob.runs).hasValue(1);
		assertThatExceptionOfType(ActionRejectedException.class)
			.isThrownBy(() -> this.actions.execute(request(click.key(), failed, ActionType.ABANDON, "probe")))
			.withMessageContaining("idempotency key");
	}

	@Test
	void restartReturnsWhileTheJobIsRunningAndTheJournalKnowsWho() throws Exception {
		long failed = failedExecution();
		CountDownLatch release = new CountDownLatch(1);
		ProbeJob.work = () -> waitFor(release);

		ActionRecord result = this.actions.execute(
				new ActionRequest(UUID.randomUUID().toString(), failed, ActionType.RESTART, "anna", "bank is back", null));

		assertThat(result.status()).isEqualTo(ActionStatus.SUCCEEDED);
		assertThat(status(result.newExecutionId())).isEqualTo(BatchStatus.STARTED);
		release.countDown();
		awaitEndOfLatest(failed);
		assertThat(this.audit.findPage(failed, null, 10).items()).singleElement().satisfies((it) -> {
			assertThat(it.user()).isEqualTo("anna");
			assertThat(it.reason()).isEqualTo("bank is back");
			assertThat(it.nodeId()).isEqualTo(this.heartbeat.nodeId());
			assertThat(Duration.between(it.requestedAt(), it.finishedAt())).isBetween(Duration.ZERO, TIMEOUT);
		});
	}

	@Test
	void retriesWhenTheDatabaseRejectsTheNewExecution() throws Exception {
		long failed = failedExecution();
		AtomicInteger calls = new AtomicInteger();
		ProbeJob.beforeCreate = () -> {
			if (calls.incrementAndGet() < 3) {
				throw new CannotAcquireLockException("another job starts at this moment");
			}
		};

		assertThat(this.actions.execute(restart(failed)).status()).isEqualTo(ActionStatus.SUCCEEDED);

		awaitEndOfLatest(failed);
		assertThat(calls).as("two failures, then success").hasValueGreaterThanOrEqualTo(3);
		assertThat(attempts(failed)).hasSize(2);
	}

	@Test
	void restartIsRejectedWhenConflictsDoNotEnd() throws Exception {
		long failed = failedExecution();
		ProbeJob.beforeCreate = () -> {
			throw new CannotAcquireLockException("another job starts at this moment");
		};

		ActionRecord result = this.actions.execute(restart(failed));

		assertThat(result.status()).isEqualTo(ActionStatus.REJECTED);
		assertThat(result.message()).contains("Try again");
		assertThat(attempts(failed)).as("nothing has started").hasSize(1);
		ProbeJob.reset();
		assertThat(this.actions.execute(restart(failed)).status()).isEqualTo(ActionStatus.SUCCEEDED);
		awaitEndOfLatest(failed);
	}

	@Test
	void failedRestartIsRecordedWithoutDetailsAndUnlocksTheExecution() throws Exception {
		long failed = failedExecution();
		ProbeJob.beforeCreate = () -> {
			throw new IllegalStateException("password=hunter2");
		};

		ActionRecord result = this.actions.execute(restart(failed));

		assertThat(result.status()).isEqualTo(ActionStatus.FAILED);
		assertThat(result.message()).contains("IllegalStateException").doesNotContain("hunter2");
		ProbeJob.reset();
		assertThat(this.actions.execute(restart(failed)).status()).isEqualTo(ActionStatus.SUCCEEDED);
		awaitEndOfLatest(failed);
	}

	@Test
	void refusesWhenTheNodeAlreadyRunsEnoughRestartedJobs() throws Exception {
		long first = failedExecution();
		long second = failedExecution();
		CountDownLatch release = new CountDownLatch(1);
		ProbeJob.work = () -> waitFor(release);
		ActionService node = node(this.jobOperator, 1);
		try {
			assertThat(node.execute(restart(first)).status()).isEqualTo(ActionStatus.SUCCEEDED);
			assertThatExceptionOfType(ActionRejectedException.class).isThrownBy(() -> node.execute(restart(second)))
				.withMessageContaining("pool-size");
			release.countDown();
			awaitEndOfLatest(first);
			await().atMost(TIMEOUT)
				.ignoreExceptions()
				.until(() -> node.execute(restart(second)).status() == ActionStatus.SUCCEEDED);
			awaitEndOfLatest(second);
		}
		finally {
			release.countDown();
			node.destroy();
		}
	}

	@Test
	void abandonNeedsConfirmationAndIsFinal() throws Exception {
		long failed = failedExecution();
		ActionRequest unconfirmed = request(UUID.randomUUID().toString(), failed, ActionType.ABANDON, null);
		assertThatExceptionOfType(ConfirmationRequiredException.class)
			.isThrownBy(() -> this.actions.execute(unconfirmed));
		assertThat(status(failed)).isEqualTo(BatchStatus.FAILED);
		assertThat(this.audit.find(unconfirmed.key())).isEmpty();

		ActionRecord result = this.actions.execute(request(unconfirmed.key(), failed, ActionType.ABANDON, "probe"));

		assertThat(result.status()).isEqualTo(ActionStatus.SUCCEEDED);
		assertThat(result.warning()).contains("never run again");
		assertThat(status(failed)).isEqualTo(BatchStatus.ABANDONED);
		assertThatExceptionOfType(ActionRejectedException.class)
			.isThrownBy(() -> this.actions.execute(restart(failed)));
	}

	/** The node loses its "finished" mark between the check and the lock. */
	@Test
	void riskThatAppearsUnderTheLockAsksForConfirmationAndKeepsTheKey() throws Exception {
		long failed = failedExecution();
		AtomicInteger checks = new AtomicInteger();
		ActionService node = node(this.jobOperator, 4, (name) -> {
			if (checks.incrementAndGet() == 2) {
				this.jdbc.update("UPDATE BATCHHARBOR_EXECUTION_NODE SET FINISHED_AT = NULL WHERE JOB_EXECUTION_ID = ?",
						failed);
			}
			return this.probe;
		});
		ActionRequest click = restart(failed);
		try {
			assertThatExceptionOfType(ConfirmationRequiredException.class).isThrownBy(() -> node.execute(click));
			assertThat(checks).hasValue(2);
			assertThat(this.audit.find(click.key())).isEmpty();

			ActionRecord confirmed = node.execute(request(click.key(), failed, ActionType.RESTART, "probe"));

			assertThat(confirmed.status()).isEqualTo(ActionStatus.SUCCEEDED);
			awaitEndOfLatest(failed);
		}
		finally {
			node.destroy();
		}
	}

	@Test
	void unreadableStepsNeedConfirmationAndDoNotHideTheExecution() throws Exception {
		long id = failedExecution();
		this.jdbc.update("UPDATE BATCH_JOB_EXECUTION SET STATUS = 'STOPPED' WHERE JOB_EXECUTION_ID = ?", id);
		this.jdbc.update("UPDATE BATCH_STEP_EXECUTION_CONTEXT SET SHORT_CONTEXT = 'garbage' WHERE STEP_EXECUTION_ID IN "
				+ "(SELECT STEP_EXECUTION_ID FROM BATCH_STEP_EXECUTION WHERE JOB_EXECUTION_ID = ?)", id);

		assertThat(this.actions.decisions(this.queries.findExecution(id).orElseThrow()))
			.filteredOn((it) -> it.type() == ActionType.RESTART)
			.singleElement()
			.satisfies((it) -> assertThat(it.warning()).contains("could not read its steps"));
	}

	@Test
	void fatalErrorIsRecordedAndNotSwallowed() throws Exception {
		long failed = failedExecution();
		JobOperator broken = mock(JobOperator.class);
		given(broken.abandon(any())).willThrow(new NoClassDefFoundError("com/example/Missing"));
		ActionService node = node(broken, 1);
		ActionRequest click = request(UUID.randomUUID().toString(), failed, ActionType.ABANDON, "probe");

		assertThatExceptionOfType(NoClassDefFoundError.class).isThrownBy(() -> node.execute(click));

		assertThat(this.audit.find(click.key()).orElseThrow().status()).isEqualTo(ActionStatus.FAILED);
		assertThat(this.actions.execute(restart(failed)).status()).as("unlocked").isEqualTo(ActionStatus.SUCCEEDED);
		awaitEndOfLatest(failed);
		node.destroy();
	}

	@Test
	void actionOfALiveNodeLocksTheExecutionAndOfADeadNodeDoesNot() throws Exception {
		long failed = failedExecution();
		this.nodes.heartbeat("other-node", "app-9");
		this.jdbc.update("INSERT INTO BATCHHARBOR_AUDIT (ACTION_KEY, JOB_EXECUTION_ID, ACTIVE_EXECUTION_ID, ACTION_TYPE, "
				+ "STATUS, USER_NAME, NODE_ID, REQUESTED_AT) SELECT ?, ?, ?, 'RESTART', 'IN_PROGRESS', 'boris', NODE_ID, "
				+ "HEARTBEAT_AT FROM BATCHHARBOR_NODE WHERE NODE_ID = 'other-node'", "orphan-" + failed, failed, failed);
		assertThatExceptionOfType(ActionRejectedException.class).isThrownBy(() -> this.actions.execute(restart(failed)))
			.withMessage("Another action is in progress: RESTART by boris");

		this.jdbc.update("UPDATE BATCHHARBOR_NODE SET HEARTBEAT_AT = HEARTBEAT_AT - INTERVAL '3600' SECOND "
				+ "WHERE NODE_ID = 'other-node'");

		assertThat(this.actions.execute(restart(failed)).status()).isEqualTo(ActionStatus.SUCCEEDED);
		assertThat(this.audit.find("orphan-" + failed)).get()
			.extracting(ActionRecord::status)
			.isEqualTo(ActionStatus.FAILED);
		awaitEndOfLatest(failed);
	}

	/** The connection breaks when the database has already saved the lock. */
	@Test
	void executionIsNotLockedForeverIfTheAnswerToTheCommitIsLost() throws Exception {
		long failed = failedExecution();
		AtomicBoolean answerIsLost = new AtomicBoolean(true);
		DataSource unreliable = new DelegatingDataSource(this.dataSource) {
			@Override
			public Connection getConnection() throws SQLException {
				Connection real = super.getConnection();
				Connection connection = mock(Connection.class, delegatesTo(real));
				willAnswer((call) -> {
					real.commit();
					if (answerIsLost.getAndSet(false)) {
						throw new SQLException("connection reset", "08006");
					}
					return null;
				}).given(connection).commit();
				return connection;
			}
		};
		ActionService node = node(this.jobOperator, 1, (name) -> this.probe, new AuditRepository(unreliable, this.dialect,
				BatchHarborTables.nextTo("BATCH_"), new SecretMasker(List.of())));
		ActionRequest click = restart(failed);
		try {
			assertThatExceptionOfType(DataAccessException.class).isThrownBy(() -> node.execute(click));
			assertThat(answerIsLost).isFalse();
			assertThat(this.audit.find(click.key())).isEmpty();
			assertThat(attempts(failed)).as("nothing has started").hasSize(1);

			assertThat(this.actions.execute(click).status()).isEqualTo(ActionStatus.SUCCEEDED);
			awaitEndOfLatest(failed);
		}
		finally {
			node.destroy();
		}
	}

	/** The new execution must not inherit the "already recovered" mark. */
	@Test
	void executionCanBeRecoveredAgainAfterTheNextCrash() throws Exception {
		long id = failedExecution();
		for (int i = 0; i < 2; i++) {
			pretendItsNodeDied(id);
			ActionRecord recovered = this.actions.execute(
					request(UUID.randomUUID().toString(), id, ActionType.RECOVER, null));
			assertThat(recovered.status()).isEqualTo(ActionStatus.SUCCEEDED);
			assertThat(status(id)).isEqualTo(BatchStatus.FAILED);
			id = this.actions.execute(restart(id)).newExecutionId();
			long restarted = id;
			await().atMost(TIMEOUT).until(() -> !status(restarted).isRunning());
		}
	}

	/** The node that split the step is dead, but its worker on another machine is not. */
	@Test
	void recoverNeedsConfirmationWhileARemoteWorkerSavesItsStep() throws Exception {
		long id = failedExecution();
		pretendItsNodeDied(id);
		this.jdbc.update("UPDATE BATCH_STEP_EXECUTION SET LAST_UPDATED = ? WHERE JOB_EXECUTION_ID = ?",
				LocalDateTime.now(), id);

		assertThatExceptionOfType(ConfirmationRequiredException.class)
			.isThrownBy(() -> this.actions.execute(request(UUID.randomUUID().toString(), id, ActionType.RECOVER, null)))
			.withMessageContaining("remote worker");
		assertThat(status(id)).isEqualTo(BatchStatus.STARTED);

		assertThat(this.actions.execute(request(UUID.randomUUID().toString(), id, ActionType.RECOVER, "probe")).status())
			.isEqualTo(ActionStatus.SUCCEEDED);
	}

	@Test
	void restartsJobsAfterTheContextIsStoppedAndStartedAgain() throws Exception {
		long failed = failedExecution();
		ActionService node = node(this.jobOperator, 1);
		GracefulStop gracefulStop = new GracefulStop(node, this.jobStarts, false, Duration.ofSeconds(1));
		try {
			gracefulStop.stop();
			assertThatExceptionOfType(ActionRejectedException.class).isThrownBy(() -> node.execute(restart(failed)))
				.withMessageContaining("shutting down");

			gracefulStop.start();

			assertThat(node.execute(restart(failed)).status()).isEqualTo(ActionStatus.SUCCEEDED);
			awaitEndOfLatest(failed);
		}
		finally {
			node.destroy();
		}
	}

	@Test
	void unknownExecution() {
		assertThatExceptionOfType(ExecutionNotFoundException.class)
			.isThrownBy(() -> this.actions.execute(restart(999_999)));
	}

	/** Spring Batch would also write to the row of the running step, which then fails now and then. */
	@Test
	void stopNeverBreaksAStepThatSavesItsProgress() {
		List<BatchStatus> results = IntStream.range(0, 20).mapToObj((i) -> {
			ProbeJob.reset();
			CompletableFuture<JobExecution> job = CompletableFuture.supplyAsync(() -> {
				try {
					return this.jobOperator.start(this.endless,
							new JobParametersBuilder().addString("id", UUID.randomUUID().toString()).toJobParameters());
				}
				catch (Exception ex) {
					throw new IllegalStateException(ex);
				}
			}, (it) -> new Thread(it).start());
			await().atMost(TIMEOUT).until(() -> ProbeJob.runs.get() > 5);
			long id = this.jobRepository.findRunningJobExecutions("endless").iterator().next().getId();
			this.actions.execute(request(UUID.randomUUID().toString(), id, ActionType.STOP, null));
			return job.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS).join().getStatus();
		}).toList();

		assertThat(results).hasSize(20).containsOnly(BatchStatus.STOPPED);
	}

	private void pretendItsNodeDied(long id) {
		String node = "dead-" + id;
		this.nodes.heartbeat(node, "app-9");
		this.jdbc.update("UPDATE BATCHHARBOR_NODE SET HEARTBEAT_AT = HEARTBEAT_AT - INTERVAL '3600' SECOND "
				+ "WHERE NODE_ID = ?", node);
		this.jdbc.update("UPDATE BATCHHARBOR_EXECUTION_NODE SET NODE_ID = ?, FINISHED_AT = NULL WHERE JOB_EXECUTION_ID = ?",
				node, id);
		for (String table : List.of("BATCH_JOB_EXECUTION", "BATCH_STEP_EXECUTION")) {
			this.jdbc.update("UPDATE " + table + " SET STATUS = 'STARTED', END_TIME = NULL, "
					+ "LAST_UPDATED = LAST_UPDATED - INTERVAL '3600' SECOND WHERE JOB_EXECUTION_ID = ?", id);
		}
	}

	private ActionService node(JobOperator operator, int poolSize) {
		return node(operator, poolSize, (name) -> this.probe);
	}

	private ActionService node(JobOperator operator, int poolSize, JobLookup jobs) {
		return node(operator, poolSize, jobs, this.audit);
	}

	private ActionService node(JobOperator operator, int poolSize, JobLookup jobs, AuditRepository journal) {
		return new ActionService(this.jobRepository, operator, jobs, this.queries, this.nodes, journal, this.jobStarts,
				this.heartbeat, poolSize);
	}

	private static ActionRequest restart(long id) {
		return request(UUID.randomUUID().toString(), id, ActionType.RESTART, null);
	}

	private static ActionRequest request(String key, long id, ActionType type, @Nullable String confirmation) {
		return new ActionRequest(key, id, type, "anna", null, confirmation);
	}

	private long failedExecution() throws Exception {
		Runnable work = ProbeJob.work;
		ProbeJob.work = () -> {
			throw new IllegalStateException("broken");
		};
		JobExecution failed = this.jobOperator.start(this.probe,
				new JobParametersBuilder().addString("id", UUID.randomUUID().toString()).toJobParameters());
		assertThat(failed.getStatus()).isEqualTo(BatchStatus.FAILED);
		ProbeJob.work = work;
		ProbeJob.runs.set(0);
		return failed.getId();
	}

	private List<Long> attempts(long id) {
		return this.queries.findExecution(id).orElseThrow().attempts().stream().map(ExecutionSummary::id).toList();
	}

	private BatchStatus status(long id) {
		return this.queries.findExecution(id).orElseThrow().status();
	}

	private void awaitEndOfLatest(long id) {
		await().atMost(TIMEOUT).until(() -> status(attempts(id).get(0)) == BatchStatus.COMPLETED);
	}

	private static <T> List<T> together(int count, Callable<T> task) {
		CyclicBarrier start = new CyclicBarrier(count);
		Supplier<T> call = () -> {
			waitFor(start);
			try {
				return task.call();
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
		};
		List<CompletableFuture<T>> calls = IntStream.range(0, count)
			.mapToObj((i) -> CompletableFuture.supplyAsync(call, (it) -> new Thread(it).start()))
			.toList();
		return calls.stream().map((it) -> it.orTimeout(TIMEOUT.toSeconds(), TimeUnit.SECONDS).join()).toList();
	}

	private static void waitFor(CyclicBarrier barrier) {
		try {
			barrier.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static void waitFor(CountDownLatch latch) {
		try {
			latch.await(TIMEOUT.toSeconds(), TimeUnit.SECONDS);
		}
		catch (InterruptedException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException ex) {
			throw new IllegalStateException(ex);
		}
	}

}
