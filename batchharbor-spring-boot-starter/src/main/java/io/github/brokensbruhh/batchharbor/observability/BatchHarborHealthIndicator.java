package io.github.brokensbruhh.batchharbor.observability;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;

import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;

import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.HealthIndicator;

/**
 * Reports whether this node's BatchHarbor heartbeat and metadata queries are healthy.
 * Stuck executions on other nodes are reported in details without marking this node down.
 */
public class BatchHarborHealthIndicator implements HealthIndicator {

	private static final Duration LOOKBACK = Duration.ofHours(24);

	private final NodeHeartbeat heartbeat;

	private final NodeRepository nodes;

	private final ExecutionQueryRepository queries;

	private final Duration staleAfter;

	private final Clock clock;

	public BatchHarborHealthIndicator(NodeHeartbeat heartbeat, NodeRepository nodes, ExecutionQueryRepository queries,
			Duration staleAfter, Clock clock) {
		this.heartbeat = heartbeat;
		this.nodes = nodes;
		this.queries = queries;
		this.staleAfter = staleAfter;
		this.clock = clock;
	}

	@Override
	public Health health() {
		Instant now = this.clock.instant();
		Instant lastBeatAt = this.heartbeat.lastBeatAt();
		String lastError = this.heartbeat.lastError();
		boolean stale = this.heartbeat.isRunning()
				&& (lastBeatAt == null || Duration.between(lastBeatAt, now).compareTo(this.staleAfter) > 0);
		long liveNodes;
		try {
			liveNodes = this.nodes.countLiveNodes(this.staleAfter);
		}
		catch (RuntimeException ex) {
			Health.Builder down = Health.down(ex).withDetail("nodeId", this.heartbeat.nodeId());
			if (lastBeatAt != null) {
				down.withDetail("lastHeartbeatAt", lastBeatAt.toString());
			}
			if (lastError != null) {
				down.withDetail("lastError", lastError);
			}
			return down.build();
		}
		Health.Builder builder = stale ? Health.down() : Health.up();
		builder.withDetail("nodeId", this.heartbeat.nodeId()).withDetail("liveNodes", liveNodes);
		try {
			long stuckExecutions = this.queries.countByState(now.minus(LOOKBACK))
				.getOrDefault(ExecutionState.STUCK, 0L);
			builder.withDetail("stuckExecutions", stuckExecutions);
		}
		catch (RuntimeException ex) {
			// Stuck count is informational; a slow or locked job table should not fail pod probes.
			builder.withDetail("stuckExecutions", "unavailable");
		}
		if (lastBeatAt != null) {
			builder.withDetail("lastHeartbeatAt", lastBeatAt.toString());
		}
		if (lastError != null) {
			builder.withDetail("error", lastError);
		}
		else if (stale) {
			builder.withDetail("error", "Heartbeat is stale");
		}
		return builder.build();
	}

}
