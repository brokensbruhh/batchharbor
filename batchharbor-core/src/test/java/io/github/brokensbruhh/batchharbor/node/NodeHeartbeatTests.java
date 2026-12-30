package io.github.brokensbruhh.batchharbor.node;

import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.LockSupport;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.transaction.CannotCreateTransactionException;
import org.springframework.transaction.TransactionSystemException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.mock;

class NodeHeartbeatTests {

	private final NodeRepository repository = mock(NodeRepository.class);

	private final List<String> direct = new ArrayList<>();

	private NodeHeartbeat beatOnce(boolean canConnect) {
		NodeHeartbeat heartbeat = new NodeHeartbeat(this.repository, Duration.ofMinutes(1), Duration.ofMinutes(2),
				(nodeId, hostName) -> {
					this.direct.add(nodeId);
					return canConnect;
				});
		heartbeat.start();
		heartbeat.stop();
		return heartbeat;
	}

	@Test
	void usesOnlyThePoolWhileItHasConnections() {
		assertThat(beatOnce(true).lastBeatAt()).isNotNull();
		assertThat(this.direct).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(classes = { CannotCreateTransactionException.class, DataAccessResourceFailureException.class,
			RecoverableDataAccessException.class, TransactionSystemException.class })
	void connectsDirectlyWhenThePoolHasNoWorkingConnection(Class<? extends RuntimeException> reason) {
		willThrow(mock(reason, CALLS_REAL_METHODS)).given(this.repository).heartbeat(anyString(), anyString());

		NodeHeartbeat heartbeat = beatOnce(true);

		assertThat(this.direct).containsExactly(heartbeat.nodeId());
		assertThat(heartbeat.lastBeatAt()).isNotNull();
		assertThat(heartbeat.lastError()).isNull();
	}

	@Test
	void reportsThePoolErrorWhenADirectConnectionIsNotPossible() {
		willThrow(new CannotCreateTransactionException("timed out")).given(this.repository)
			.heartbeat(anyString(), anyString());

		NodeHeartbeat heartbeat = beatOnce(false);

		assertThat(heartbeat.lastBeatAt()).isNull();
		assertThat(heartbeat.lastError()).contains("timed out");
	}

	@Test
	void doesNotRepeatAFailedStatementOverADirectConnection() {
		willThrow(new BadSqlGrammarException("update", "UPDATE", new SQLException("no table\n  Position: 8")))
			.given(this.repository)
			.heartbeat(anyString(), anyString());

		assertThat(beatOnce(true).lastError()).isEqualTo("no table");
		assertThat(this.direct).isEmpty();
	}

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void doesNotCountTheTimeWithoutTheDatabase(CapturedOutput output) throws InterruptedException {
		AtomicBoolean down = databaseThatMayGoDown();
		Duration staleAfter = Duration.ofSeconds(1);
		NodeHeartbeat heartbeat = new NodeHeartbeat(this.repository, Duration.ofMillis(50), staleAfter);
		try {
			heartbeat.start();
			assertThat(heartbeat.allowedSilence()).isEqualTo(staleAfter);

			down.set(true);
			await().until(() -> heartbeat.lastError() != null);
			Thread.sleep(1100);
			assertThat(heartbeat.allowedSilence()).isGreaterThanOrEqualTo(Duration.ofMillis(2100));

			down.set(false);
			await().until(() -> heartbeat.lastError() == null);
			assertThat(heartbeat.allowedSilence()).as("the others may not have written yet")
				.isGreaterThanOrEqualTo(Duration.ofMillis(2100));
			await().atMost(Duration.ofSeconds(5)).until(() -> heartbeat.allowedSilence().equals(staleAfter));
			assertThat(output).doesNotContain("could consider this one dead");
		}
		finally {
			heartbeat.stop();
		}
	}

	/** Jobs may keep the pool busy for hours, and dead nodes have to be noticed all the same. */
	@Test
	void waitingForABusyPoolIsNotAnOutage() throws InterruptedException {
		willAnswer((call) -> {
			Thread.sleep(200);
			throw new CannotCreateTransactionException("timed out");
		}).given(this.repository).heartbeat(anyString(), anyString());
		NodeHeartbeat heartbeat = new NodeHeartbeat(this.repository, Duration.ofMillis(20), Duration.ofMillis(100),
				(nodeId, hostName) -> this.direct.add(nodeId));
		try {
			heartbeat.start();
			await().until(() -> this.direct.size() > 3);
			await().until(() -> heartbeat.allowedSilence().equals(Duration.ofMillis(100)));
		}
		finally {
			heartbeat.stop();
		}
	}

	/** Waiting for the pool and then for a direct connection may take as long as {@code staleAfter}. */
	@Test
	void theOutageBeginsBeforeTheDirectConnectionFails() {
		AtomicBoolean down = databaseThatMayGoDown();
		Duration staleAfter = Duration.ofMillis(100);
		CompletableFuture<Boolean> connected = new CompletableFuture<>();
		NodeHeartbeat heartbeat = new NodeHeartbeat(this.repository, Duration.ofMillis(20), staleAfter,
				(nodeId, hostName) -> {
					this.direct.add(nodeId);
					return connected.join();
				});
		try {
			heartbeat.start();
			down.set(true);
			await().until(() -> !this.direct.isEmpty());
			assertThat(heartbeat.allowedSilence()).isGreaterThan(staleAfter);
		}
		finally {
			connected.complete(false);
			heartbeat.stop();
		}
	}

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void saysThatTheOthersCouldConsiderThisNodeDead(CapturedOutput output) {
		AtomicBoolean busy = databaseThatMayGoDown();
		NodeHeartbeat heartbeat = new NodeHeartbeat(this.repository, Duration.ofMillis(20), Duration.ofMillis(100),
				(nodeId, hostName) -> {
					LockSupport.parkNanos(Duration.ofMillis(200).toNanos());
					return true;
				});
		try {
			heartbeat.start();
			busy.set(true);
			await().untilAsserted(() -> assertThat(output).contains("could consider this one dead"));
		}
		finally {
			heartbeat.stop();
		}
	}

	/** For example, the user of the database may only read. */
	@Test
	void judgesTheOthersEvenIfItHasNeverWritten() throws InterruptedException {
		databaseThatMayGoDown().set(true);
		NodeHeartbeat heartbeat = new NodeHeartbeat(this.repository, Duration.ofMillis(20), Duration.ofMillis(100));
		try {
			heartbeat.start();
			Thread.sleep(200);
			assertThat(heartbeat.allowedSilence()).isEqualTo(Duration.ofMillis(100));
		}
		finally {
			heartbeat.stop();
		}
	}

	private AtomicBoolean databaseThatMayGoDown() {
		AtomicBoolean down = new AtomicBoolean();
		willAnswer((call) -> {
			if (down.get()) {
				throw new DataAccessResourceFailureException("connection refused");
			}
			return null;
		}).given(this.repository).heartbeat(anyString(), anyString());
		return down;
	}

}
