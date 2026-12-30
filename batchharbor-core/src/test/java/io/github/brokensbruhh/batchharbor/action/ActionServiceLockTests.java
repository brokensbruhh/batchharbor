package io.github.brokensbruhh.batchharbor.action;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import io.github.brokensbruhh.batchharbor.node.JobStarts;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeLiveness;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionDetails;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.dao.OptimisticLockingFailureException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.CannotCreateTransactionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class ActionServiceLockTests {

	private final AuditRepository audit = mock(AuditRepository.class);

	private final JobOperator operator = mock(JobOperator.class);

	private final NodeRepository nodes = mock(NodeRepository.class);

	private final ActionRequest stop = new ActionRequest("key", 1, ActionType.STOP, "anna", null, null);

	private final ExecutionDetails execution = mock(ExecutionDetails.class, RETURNS_DEEP_STUBS);

	private ActionService service;

	@BeforeEach
	void runningExecution() {
		given(this.execution.status()).willReturn(BatchStatus.STARTED);
		ExecutionSummary summary = mock(ExecutionSummary.class);
		given(summary.id()).willReturn(1L);
		given(summary.jobName()).willReturn("job");
		given(this.execution.summary()).willReturn(summary);
		given(this.execution.attempts()).willReturn(List.of(summary));
		ExecutionQueryRepository queries = mock(ExecutionQueryRepository.class);
		given(queries.findExecution(1)).willReturn(Optional.of(this.execution));
		given(this.nodes.liveness(1, Duration.ofSeconds(60))).willReturn(NodeLiveness.ALIVE);
		JobRepository jobRepository = mock(JobRepository.class);
		given(jobRepository.getJobExecution(1)).willReturn(new JobExecution(1, new JobInstance(1, "job"), new JobParameters()));
		Job job = mock(Job.class);
		given(job.isRestartable()).willReturn(true);
		this.service = new ActionService(jobRepository, this.operator, (name) -> job, queries, this.nodes, this.audit,
				new JobStarts(), new NodeHeartbeat(this.nodes, Duration.ofSeconds(10), Duration.ofSeconds(60)), 1);
	}

	/** The user gets an answer that makes sense, not "unexpected error". */
	@ParameterizedTest
	@ValueSource(classes = { DuplicateKeyException.class, CannotAcquireLockException.class })
	void rejectsTheActionIfTheLockIsNeverFree(Class<? extends RuntimeException> reason) {
		willThrow(reason).given(this.audit).begin(any(), any(), any(), any());

		assertThatExceptionOfType(ActionRejectedException.class).isThrownBy(() -> this.service.execute(this.stop))
			.withMessageContaining("Try again");

		verifyNoInteractions(this.operator);
	}

	@Test
	void rejectsTheActionIfTheJobAlwaysGetsInTheWay() throws Exception {
		given(this.operator.stop(any(JobExecution.class))).willThrow(CannotAcquireLockException.class);

		assertThatExceptionOfType(ActionRejectedException.class).isThrownBy(() -> this.service.execute(this.stop))
			.withMessageContaining("Try again");

		verify(this.audit).finish(eq("key"), eq(ActionStatus.REJECTED), contains("Try again"), isNull());
	}

	/** Spring Batch marks the execution first and may fail after that. */
	@Test
	void aStopThatIsHalfDoneIsDone() throws Exception {
		given(this.operator.stop(any(JobExecution.class))).willAnswer((call) -> {
			given(this.execution.status()).willReturn(BatchStatus.STOPPED);
			given(this.audit.find("key")).willReturn(Optional.of(record(ActionStatus.SUCCEEDED)));
			throw new OptimisticLockingFailureException("wrong version");
		});

		this.service.execute(this.stop);

		verify(this.operator).stop(any(JobExecution.class));
		verify(this.audit).finish(eq("key"), eq(ActionStatus.SUCCEEDED), isNull(), isNull());
	}

	@Test
	void doesNotStartJobsOnANodeThatShutsDown() {
		given(this.execution.status()).willReturn(BatchStatus.FAILED);
		this.service.refuseRestarts();

		assertThatExceptionOfType(ActionRejectedException.class)
			.isThrownBy(() -> this.service.execute(new ActionRequest("key", 1, ActionType.RESTART, "anna", null, "job")))
			.withMessageContaining("shutting down");

		verifyNoInteractions(this.operator);
	}

	@Test
	void returnsEarlierResultWhenSameKeyFinishesBeforePolicyCheck() {
		given(this.execution.status()).willReturn(BatchStatus.STOPPED);
		ActionRecord earlier = record(ActionStatus.SUCCEEDED);
		given(this.audit.find("key")).willReturn(Optional.empty(), Optional.of(earlier));

		assertThat(this.service.execute(this.stop)).isSameAs(earlier);
		verifyNoInteractions(this.operator);
	}

	/** Otherwise the execution stays locked until this node is restarted. */
	@Test
	void recordsTheResultWhenTheDatabaseIsBack() throws Exception {
		AtomicInteger calls = new AtomicInteger();
		willAnswer((call) -> {
			if (calls.incrementAndGet() <= 10) {
				throw new DataAccessResourceFailureException("connection refused");
			}
			return null;
		}).given(this.audit).finish(any(), any(), any(), any());
		given(this.audit.find("key")).willReturn(Optional.empty(), Optional.of(record(ActionStatus.IN_PROGRESS)));

		assertThat(this.service.execute(this.stop).status()).isEqualTo(ActionStatus.IN_PROGRESS);

		verify(this.audit, timeout(10_000).times(11)).finish("key", ActionStatus.SUCCEEDED, null, null);
		verify(this.operator).stop(any(JobExecution.class));
		this.service.destroy();
	}

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void triesToRecordTheResultLessOftenAndSaysWhy(CapturedOutput output) {
		AtomicReference<Runnable> attempt = new AtomicReference<>();
		List<Long> pauses = new ArrayList<>();
		ScheduledExecutorService journal = mock(ScheduledExecutorService.class);
		given(journal.schedule(any(Runnable.class), anyLong(), eq(TimeUnit.MILLISECONDS))).willAnswer((call) -> {
			attempt.set(call.getArgument(0));
			pauses.add(call.getArgument(1));
			return null;
		});
		ReflectionTestUtils.setField(this.service, "journal", journal);
		given(this.audit.find("key")).willReturn(Optional.empty(), Optional.of(record(ActionStatus.IN_PROGRESS)));
		willThrow(new DataAccessResourceFailureException("connection refused")).given(this.audit)
			.finish(any(), any(), any(), any());
		this.service.execute(this.stop);

		willThrow(new BadSqlGrammarException("update", "UPDATE", new SQLException("permission denied"))).given(this.audit)
			.finish(any(), any(), any(), any());
		for (int i = 0; i < 6; i++) {
			attempt.get().run();
		}

		assertThat(pauses).containsExactly(2_000L, 4_000L, 8_000L, 16_000L, 32_000L, 60_000L, 60_000L);
		assertThat(output).containsOnlyOnce("still could not record that action key is SUCCEEDED")
			.contains("permission denied");
	}

	/** Every attempt waits for the pool, which gives up after 30 seconds by default. */
	@Test
	@Timeout(5)
	void answersWithoutTheDatabase() {
		willAnswer((call) -> {
			Thread.sleep(1500);
			throw new CannotCreateTransactionException("timed out");
		}).given(this.audit).finish(any(), any(), any(), any());
		given(this.audit.find("key")).willReturn(Optional.empty())
			.willThrow(new CannotGetJdbcConnectionException("timed out"));

		assertThatExceptionOfType(CannotGetJdbcConnectionException.class)
			.isThrownBy(() -> this.service.execute(this.stop));
	}

	@Test
	void unlocksTheExecutionIfTheAnswerToTheCommitIsLost() {
		willAnswer((call) -> {
			call.getArgument(3, KeyHolder.class).getKeyList().add(Map.of("AUDIT_ID", 7L));
			throw new DataAccessResourceFailureException("connection reset");
		}).given(this.audit).begin(any(), any(), any(), any());
		willThrow(DataAccessResourceFailureException.class).willDoNothing().given(this.audit).cancel(7L);

		assertThatExceptionOfType(DataAccessResourceFailureException.class)
			.isThrownBy(() -> this.service.execute(this.stop));

		verify(this.audit, times(2)).cancel(7L);
		verifyNoInteractions(this.operator);
	}

	/** The risk appears under the lock, and at the same moment the journal cannot be changed. */
	@Test
	void unlocksTheExecutionIfTheActionCannotBeCancelled() {
		given(this.execution.status()).willReturn(BatchStatus.FAILED);
		given(this.nodes.isFinished(1)).willReturn(true, false);
		willThrow(DataAccessResourceFailureException.class).given(this.audit).cancel("key");

		assertThatExceptionOfType(ConfirmationRequiredException.class)
			.isThrownBy(() -> this.service.execute(new ActionRequest("key", 1, ActionType.RESTART, "anna", null, null)));

		verify(this.audit).finish(eq("key"), eq(ActionStatus.REJECTED), contains("Try again"), isNull());
	}

	private static ActionRecord record(ActionStatus status) {
		return new ActionRecord(1, "key", 1, ActionType.STOP, status, "anna", null, null, null, null, null, null, null);
	}

}
