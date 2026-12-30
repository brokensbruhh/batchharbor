package io.github.brokensbruhh.batchharbor.observability;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;

import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willReturn;
import static org.mockito.Mockito.mock;

class BatchHarborMetricsTests {

	private static final Duration TTL = Duration.ofMillis(50);

	private static final Duration PATIENCE = Duration.ofMillis(200);

	private final ExecutionQueryRepository queries = mock(ExecutionQueryRepository.class);

	private final NodeRepository nodes = mock(NodeRepository.class);

	private final SimpleMeterRegistry registry = new SimpleMeterRegistry();

	private final CountDownLatch connection = new CountDownLatch(1);

	private BatchHarborMetrics metrics;

	private void start(Duration maxAge) {
		this.metrics = new BatchHarborMetrics(this.queries, this.nodes, null, mock(NodeHeartbeat.class),
				new CachedQuery.Timing(TTL, PATIENCE, maxAge));
		this.metrics.bindTo(this.registry);
	}

	@AfterEach
	void stop() {
		this.connection.countDown();
		this.metrics.destroy();
	}

	private double stuck() {
		return this.registry.get("batchharbor.executions.stuck").gauge().value();
	}

	private double alive() {
		return this.registry.get("batchharbor.nodes.alive").gauge().value();
	}

	private void occupyAllConnections() throws InterruptedException {
		given(this.queries.countStuck()).willAnswer((call) -> {
			this.connection.await();
			return 7L;
		});
		given(this.nodes.countLiveNodes(any())).willAnswer((call) -> {
			this.connection.await();
			return 5L;
		});
		Thread.sleep(TTL.toMillis() * 2);
	}

	@Test
	void doesNotWaitForAConnection() throws Exception {
		given(this.queries.countStuck()).willReturn(2L);
		given(this.nodes.countLiveNodes(any())).willReturn(3L);
		start(Duration.ofMinutes(1));
		assertThat(stuck()).isEqualTo(2);
		assertThat(alive()).isEqualTo(3);
		occupyAllConnections();

		long start = System.nanoTime();
		assertThat(stuck()).as("the last known value").isEqualTo(2);
		assertThat(alive()).isEqualTo(3);
		stuck();
		assertThat(Duration.ofNanos(System.nanoTime() - start)).as("all gauges wait once")
			.isLessThan(PATIENCE.multipliedBy(2));

		this.connection.countDown();
		await().atMost(Duration.ofSeconds(5)).until(() -> stuck() == 7);
	}

	@Test
	void doesNotShowOldValuesForever() throws Exception {
		given(this.queries.countStuck()).willReturn(2L);
		start(Duration.ofMillis(400));
		assertThat(stuck()).isEqualTo(2);
		occupyAllConnections();

		await().atMost(Duration.ofSeconds(5)).until(() -> Double.isNaN(stuck()));
	}

	@Test
	void showsTheLastValueAfterThePoolHasGivenUp() throws Exception {
		given(this.queries.countStuck()).willReturn(2L)
			.willThrow(new CannotGetJdbcConnectionException("timed out"));
		start(Duration.ofSeconds(2));
		assertThat(stuck()).isEqualTo(2);
		Thread.sleep(TTL.toMillis() * 2);

		assertThat(stuck()).isEqualTo(2);
		await().atMost(Duration.ofSeconds(5)).until(() -> Double.isNaN(stuck()));
	}

	/** For example, it takes too long because of a large history. */
	@Test
	void countsTheNodesEvenIfTheStuckExecutionsCannotBeCounted() {
		given(this.queries.countStuck()).willThrow(new QueryTimeoutException("10 seconds"));
		given(this.nodes.countLiveNodes(any())).willReturn(3L);
		start(Duration.ofMinutes(1));
		assertThat(alive()).isEqualTo(3);
		assertThat(stuck()).isNaN();
	}

	@Test
	void hasNoValueUntilTheFirstAnswer() throws Exception {
		start(Duration.ofMinutes(1));
		occupyAllConnections();
		assertThat(stuck()).isNaN();
	}

	@Test
	void recoversAfterAnError() {
		given(this.queries.countStuck()).willThrow(new IllegalStateException("db down"));
		start(Duration.ofMinutes(1));
		assertThat(stuck()).isNaN();

		willReturn(3L).given(this.queries).countStuck();
		await().atMost(Duration.ofSeconds(5)).until(() -> stuck() == 3);
	}

}
