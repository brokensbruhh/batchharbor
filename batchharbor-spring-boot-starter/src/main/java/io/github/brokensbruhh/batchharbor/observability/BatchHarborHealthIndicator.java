package io.github.brokensbruhh.batchharbor.observability;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import org.jspecify.annotations.Nullable;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

/**
 * Reports whether this node's BatchHarbor heartbeat and metadata queries are healthy.
 * Stuck executions on other nodes are reported in details without marking this node down.
 */
public class BatchHarborHealthIndicator implements HealthIndicator, DisposableBean {

	/** Kubernetes gives a probe one second by default. */
	private static final CachedQuery.Timing DEFAULT_TIMING = new CachedQuery.Timing(Duration.ofSeconds(2),
			Duration.ofMillis(500), Duration.ofMinutes(1));

	private static final String UNAVAILABLE = "unavailable";

	private final NodeHeartbeat heartbeat;

	private final Clock clock;

	private final CachedQuery<Counts> counts;

	public BatchHarborHealthIndicator(NodeHeartbeat heartbeat, NodeRepository nodes, ExecutionQueryRepository queries,
			Clock clock) {
		this(heartbeat, nodes, queries, clock, DEFAULT_TIMING);
	}

	BatchHarborHealthIndicator(NodeHeartbeat heartbeat, NodeRepository nodes, ExecutionQueryRepository queries,
			Clock clock, CachedQuery.Timing timing) {
		this.heartbeat = heartbeat;
		this.clock = clock;
		this.counts = new CachedQuery<>("batchharbor-health", () -> count(nodes, queries, heartbeat), timing);
	}

	private static Counts count(NodeRepository nodes, ExecutionQueryRepository queries, NodeHeartbeat heartbeat) {
		long liveNodes = nodes.countLiveNodes(heartbeat.allowedSilence());
		try {
			return new Counts(liveNodes, queries.countStuck());
		}
		catch (RuntimeException ex) {
			// Stuck count is informational; a slow or locked job table should not fail pod probes.
			return new Counts(liveNodes, null);
		}
	}

	@Override
	public Health health() {
		Instant now = this.clock.instant();
		Instant lastBeatAt = this.heartbeat.lastBeatAt();
		String lastError = this.heartbeat.lastError();
		boolean stale = this.heartbeat.isRunning()
				&& (lastBeatAt == null || Duration.between(lastBeatAt, now).compareTo(this.heartbeat.staleAfter()) > 0);
		CachedQuery.Answer<Counts> answer = this.counts.get();
		Throwable error = answer.error();
		// If the heartbeat gets through, the database works, and the pool is just busy.
		boolean busyPool = error instanceof CannotGetJdbcConnectionException && this.heartbeat.isRunning() && !stale
				&& lastError == null;
		if (error != null && !busyPool) {
			Health.Builder down = Health.down(error).withDetail("nodeId", this.heartbeat.nodeId());
			if (lastBeatAt != null) {
				down.withDetail("lastHeartbeatAt", lastBeatAt.toString());
			}
			if (lastError != null) {
				down.withDetail("heartbeatError", lastError);
			}
			return down.build();
		}
		Health.Builder builder = stale ? Health.down() : Health.up();
		Counts counts = answer.value();
		builder.withDetail("nodeId", this.heartbeat.nodeId())
			.withDetail("liveNodes", (counts != null) ? counts.liveNodes() : UNAVAILABLE)
			.withDetail("stuckExecutions",
					(counts != null && counts.stuckExecutions() != null) ? counts.stuckExecutions() : UNAVAILABLE);
		if (lastBeatAt != null) {
			builder.withDetail("lastHeartbeatAt", lastBeatAt.toString());
		}
		if (lastError != null) {
			builder.withDetail("heartbeatError", lastError);
		}
		if (stale) {
			builder.withDetail("error", "Heartbeat is stale");
		}
		return builder.build();
	}

	@Override
	public void destroy() {
		this.counts.close();
	}

	private record Counts(long liveNodes, @Nullable Long stuckExecutions) {
	}

}
