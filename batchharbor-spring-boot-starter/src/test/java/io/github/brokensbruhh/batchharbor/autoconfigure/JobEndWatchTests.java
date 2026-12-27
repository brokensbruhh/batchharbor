package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import io.github.brokensbruhh.batchharbor.node.JobEndWatch;
import io.github.brokensbruhh.batchharbor.node.JobStarts;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.node.NodeTrackingListener;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.InOrder;

import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.JobInterruptedException;
import org.springframework.batch.core.job.SimpleJob;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.listener.JobExecutionListener;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.PermissionDeniedDataAccessException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.transaction.CannotCreateTransactionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.after;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/** Runs a real job, so that Spring Batch itself decides which listeners to call. */
class JobEndWatchTests {

	private final SimpleJob job = new SimpleJob("job");

	private final JobRepository jobRepository = mock(JobRepository.class);

	private final NodeRepository nodes = mock(NodeRepository.class);

	private final JobStarts jobStarts = new JobStarts();

	private NodeTrackingListener tracking;

	private JobEndWatch watch;

	@BeforeEach
	void start() {
		this.job.setJobRepository(this.jobRepository);
		willAnswer((call) -> {
			call.getArgument(0, JobExecution.class).incrementVersion();
			return null;
		}).given(this.jobRepository).update(any(JobExecution.class));
		this.tracking = new NodeTrackingListener(this.nodes, mock(NodeHeartbeat.class), this.jobStarts,
				new SecretMasker(List.of()));
		this.watch = new JobEndWatch(this.tracking, Duration.ofMillis(20), Duration.ofMillis(300));
		this.watch.start();
	}

	@AfterEach
	void stop() {
		this.watch.stop();
	}

	private void run() {
		StaticListableBeanFactory beans = new StaticListableBeanFactory();
		beans.addBean("tracking", this.tracking);
		new NodeTrackingPostProcessor(beans.getBeanProvider(NodeTrackingListener.class))
			.postProcessAfterInitialization(this.job, "job");
		JobExecution execution = new JobExecution(1L, new JobInstance(1L, "job"), new JobParameters());
		execution.setVersion(0);
		try {
			this.job.execute(execution);
		}
		catch (JobInterruptedException ex) {
			throw new IllegalStateException(ex);
		}
	}

	@Test
	void recordsTheEndThatSpringBatchCouldNotSave() {
		willAnswer((call) -> {
			if (call.getArgument(0, JobExecution.class).getEndTime() != null) {
				throw new DataAccessResourceFailureException("connection refused");
			}
			return null;
		}).given(this.jobRepository).update(any(JobExecution.class));

		assertThatExceptionOfType(DataAccessResourceFailureException.class).isThrownBy(this::run);

		verify(this.nodes, never()).markFinished(anyLong(), any(), any());
		verify(this.nodes, timeout(5000)).markFinished(eq(1L), any(), any());
		await().atMost(Duration.ofSeconds(5)).until(() -> this.jobStarts.running().isEmpty());
	}

	/** Spring Batch does not call the remaining listeners then. */
	@Test
	void recordsTheEndIfAListenerOfTheApplicationFails() {
		this.job.registerJobExecutionListener(afterJob(() -> {
			throw new IllegalStateException("mail server is down");
		}));

		run();

		verify(this.nodes, timeout(5000)).markFinished(eq(1L), any(), any());
		await().atMost(Duration.ofSeconds(5)).until(() -> this.jobStarts.running().isEmpty());
	}

	@Test
	void waitsForListenersOfTheApplication() {
		CountDownLatch release = new CountDownLatch(1);
		this.job.registerJobExecutionListener(afterJob(() -> waitFor(release)));
		CompletableFuture<Void> running = CompletableFuture.runAsync(this::run);

		verify(this.nodes, after(1000).never()).markFinished(anyLong(), any(), any());
		assertThat(this.jobStarts.running()).containsKey(1L);

		release.countDown();
		running.join();
		verify(this.nodes).markFinished(eq(1L), any(), any());
	}

	@Test
	void doesNotRecordTheEndTwiceIfTheDatabaseIsSlow() {
		willAnswer((call) -> {
			Thread.sleep(500);
			return null;
		}).given(this.nodes).markFinished(anyLong(), any(), any());

		run();

		verify(this.nodes).markFinished(eq(1L), any(), any());
	}

	@Test
	void triesAgainIfTheEndCannotBeRecorded() {
		willThrow(DataAccessResourceFailureException.class).willThrow(DataAccessResourceFailureException.class)
			.willDoNothing()
			.given(this.nodes)
			.markFinished(anyLong(), any(), any());

		run();

		assertThat(this.jobStarts.running()).as("nobody waits for it at shutdown").isEmpty();
		verify(this.nodes, timeout(5000).times(3)).markFinished(eq(1L), any(), any());
	}

	static List<DataAccessException> errorsThatDoNotGoAway() {
		SQLException cause = new SQLException("no such table or no rights to it");
		return List.of(new BadSqlGrammarException("insert", "INSERT", cause),
				new PermissionDeniedDataAccessException("insert", cause));
	}

	@ParameterizedTest
	@MethodSource("errorsThatDoNotGoAway")
	void forgetsTheJobIfItsTableCannotBeUsed(DataAccessException error) {
		willThrow(error).given(this.nodes).bind(anyLong(), any());
		willThrow(error).given(this.nodes).markFinished(anyLong(), any(), any());

		run();

		await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
			clearInvocations(this.nodes);
			Thread.sleep(300);
			verifyNoInteractions(this.nodes);
		});
	}

	@Test
	void recordsTheNodeWhileTheJobWorks() {
		allConnectionsAreInUseAtTheStart();
		CountDownLatch release = new CountDownLatch(1);
		this.job.registerJobExecutionListener(beforeJob(() -> waitFor(release)));
		CompletableFuture<Void> running = CompletableFuture.runAsync(this::run);

		verify(this.nodes, timeout(5000).times(2)).bind(eq(1L), any());
		verify(this.nodes, after(300).never()).markFinished(anyLong(), any(), any());

		release.countDown();
		running.join();
		verify(this.nodes).markFinished(eq(1L), any(), any());
		verify(this.nodes, times(2)).bind(eq(1L), any());
	}

	/** The application may exit right after the job. */
	@Test
	void recordsTheNodeAndTheEndTogetherIfTheJobIsShort() {
		this.watch.stop();
		allConnectionsAreInUseAtTheStart();

		run();

		InOrder order = inOrder(this.nodes);
		order.verify(this.nodes, times(2)).bind(eq(1L), any());
		order.verify(this.nodes).markFinished(eq(1L), any(), any());
	}

	@Test
	void jobEndsWhileItsNodeIsBeingRecorded() {
		CountDownLatch waiting = new CountDownLatch(1);
		CountDownLatch connection = new CountDownLatch(1);
		willThrow(new CannotCreateTransactionException("timed out")).willAnswer((call) -> {
			waiting.countDown();
			waitFor(connection);
			return null;
		}).willDoNothing().given(this.nodes).bind(anyLong(), any());
		this.job.registerJobExecutionListener(beforeJob(() -> waitFor(waiting)));

		run();

		assertThat(connection.getCount()).as("the job did not wait for the connection").isOne();
		assertThat(this.jobStarts.running()).isEmpty();
		verify(this.nodes, never()).markFinished(anyLong(), any(), any());

		connection.countDown();
		verify(this.nodes, timeout(5000)).markFinished(eq(1L), any(), any());
		verify(this.nodes, after(300).times(2)).bind(eq(1L), any());
	}

	private void allConnectionsAreInUseAtTheStart() {
		willThrow(new CannotCreateTransactionException("timed out")).willDoNothing()
			.given(this.nodes)
			.bind(anyLong(), any());
	}

	private static void waitFor(CountDownLatch latch) {
		try {
			assertThat(latch.await(10, TimeUnit.SECONDS)).isTrue();
		}
		catch (InterruptedException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static JobExecutionListener beforeJob(Runnable action) {
		return new JobExecutionListener() {
			@Override
			public void beforeJob(JobExecution jobExecution) {
				action.run();
			}
		};
	}

	private static JobExecutionListener afterJob(Runnable action) {
		return new JobExecutionListener() {
			@Override
			public void afterJob(JobExecution jobExecution) {
				action.run();
			}
		};
	}

}
