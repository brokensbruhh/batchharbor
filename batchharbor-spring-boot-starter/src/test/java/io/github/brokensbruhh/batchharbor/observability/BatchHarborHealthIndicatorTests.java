package io.github.brokensbruhh.batchharbor.observability;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CountDownLatch;

import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

@Timeout(20)
class BatchHarborHealthIndicatorTests {

	private static final Instant NOW = Instant.parse("2026-12-27T12:00:00Z");

	private final NodeHeartbeat heartbeat = mock(NodeHeartbeat.class);

	private final NodeRepository nodes = mock(NodeRepository.class);

	private final CountDownLatch connection = new CountDownLatch(1);

	private final ExecutionQueryRepository queries = mock(ExecutionQueryRepository.class);

	private final Clock clock = Clock.fixed(NOW, ZoneOffset.UTC);

	/** Asks the database every time. */
	private final BatchHarborHealthIndicator indicator = new BatchHarborHealthIndicator(this.heartbeat, this.nodes,
			this.queries, this.clock,
			new CachedQuery.Timing(Duration.ZERO, Duration.ofMillis(500), Duration.ofMinutes(1)));

	@BeforeEach
	void heartbeatWorks() {
		given(this.heartbeat.nodeId()).willReturn("node-1");
		given(this.heartbeat.isRunning()).willReturn(true);
		given(this.heartbeat.staleAfter()).willReturn(Duration.ofMinutes(1));
		given(this.heartbeat.lastBeatAt()).willReturn(NOW.minusSeconds(10));
	}

	@AfterEach
	void stop() {
		this.connection.countDown();
		this.indicator.destroy();
	}

	@Test
	void doesNotWaitForAConnection() {
		given(this.nodes.countLiveNodes(any())).willReturn(2L).willAnswer((call) -> {
			this.connection.await();
			return 3L;
		});
		assertThat(this.indicator.health().getDetails()).containsEntry("liveNodes", 2L);

		Health health = this.indicator.health();
		assertThat(health.getStatus()).isEqualTo(Status.UP);
		assertThat(health.getDetails()).as("the last known value").containsEntry("liveNodes", 2L);

		this.connection.countDown();
		await().atMost(Duration.ofSeconds(5))
			.untilAsserted(() -> assertThat(this.indicator.health().getDetails()).containsEntry("liveNodes", 3L));
	}

	/** Anyone may be able to call the health endpoint, as often as they like. */
	@Test
	void askingOftenDoesNotLoadTheDatabase() {
		given(this.nodes.countLiveNodes(any())).willReturn(2L);
		BatchHarborHealthIndicator indicator = new BatchHarborHealthIndicator(this.heartbeat, this.nodes, this.queries,
				this.clock);
		for (int i = 0; i < 5; i++) {
			assertThat(indicator.health().getDetails()).containsEntry("liveNodes", 2L);
		}
		verify(this.nodes, times(1)).countLiveNodes(any());
		indicator.destroy();
	}

	@Test
	void busyPoolIsNotAFailureWhileTheHeartbeatWorks() {
		given(this.nodes.countLiveNodes(any())).willThrow(new CannotGetJdbcConnectionException("timed out"));

		Health health = this.indicator.health();
		assertThat(health.getStatus()).isEqualTo(Status.UP);
		assertThat(health.getDetails()).containsEntry("liveNodes", "unavailable")
			.containsEntry("stuckExecutions", "unavailable");

		given(this.heartbeat.lastError()).willReturn("connection refused");
		assertThat(this.indicator.health().getStatus()).isEqualTo(Status.DOWN);
	}

	@Test
	void reportsAFailureThatIsNoticedLate() {
		given(this.nodes.countLiveNodes(any())).willAnswer((call) -> {
			Thread.sleep(1500);
			throw new DataAccessResourceFailureException("connection refused");
		});

		assertThat(this.indicator.health().getStatus()).as("not known yet").isEqualTo(Status.UP);
		await().atMost(Duration.ofSeconds(5)).until(() -> this.indicator.health().getStatus() == Status.DOWN);
	}

}
