package io.github.brokensbruhh.batchharbor.observability;

import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.IntSupplier;

import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.ActionType;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.MeterBinder;
import org.jspecify.annotations.Nullable;

import org.springframework.beans.factory.DisposableBean;

/**
 * Exposes BatchHarbor gauges and action counters/timers to Micrometer.
 */
public class BatchHarborMetrics implements MeterBinder, ActionService.ActionListener, DisposableBean {

	private static final CachedQuery.Timing DEFAULT_TIMING = new CachedQuery.Timing(Duration.ofSeconds(5),
			Duration.ofSeconds(1), Duration.ofMinutes(1));

	private final @Nullable IntSupplier openStreams;

	private final Set<MeterRegistry> registries = ConcurrentHashMap.newKeySet();

	private final CachedQuery<Counts> counts;

	public BatchHarborMetrics(ExecutionQueryRepository queries, NodeRepository nodes,
			@Nullable IntSupplier openStreams, Duration staleAfter) {
		this(queries, nodes, openStreams, staleAfter, DEFAULT_TIMING);
	}

	BatchHarborMetrics(ExecutionQueryRepository queries, NodeRepository nodes, @Nullable IntSupplier openStreams,
			Duration staleAfter, CachedQuery.Timing timing) {
		this.openStreams = openStreams;
		this.counts = new CachedQuery<>("batchharbor-metrics",
				() -> new Counts(queries.countStuck(), nodes.countLiveNodes(staleAfter)), timing);
	}

	/** The clock is not used any more. Left so that code written for 0.2.0 still works. */
	@Deprecated(since = "0.2.1")
	public BatchHarborMetrics(ExecutionQueryRepository queries, NodeRepository nodes,
			@Nullable IntSupplier openStreams, Duration staleAfter, Clock clock) {
		this(queries, nodes, openStreams, staleAfter);
	}

	@Override
	public void bindTo(MeterRegistry registry) {
		this.registries.add(registry);
		Gauge.builder("batchharbor.executions.stuck", this, BatchHarborMetrics::stuckExecutions)
			.description("Unfinished job executions whose node stopped sending heartbeats or whose end was not saved")
			.register(registry);
		Gauge.builder("batchharbor.nodes.alive", this, BatchHarborMetrics::aliveNodes)
			.description("Nodes with a fresh heartbeat")
			.register(registry);
		if (this.openStreams != null) {
			Gauge.builder("batchharbor.live.streams", this.openStreams, IntSupplier::getAsInt)
				.description("Open SSE dashboard streams on this node")
				.register(registry);
		}
	}

	@Override
	public void onAction(ActionType type, String outcome, Duration duration) {
		String actionType = type.name().toLowerCase(Locale.ROOT);
		for (MeterRegistry registry : this.registries) {
			Counter.builder("batchharbor.actions")
				.description("Operator actions executed through BatchHarbor")
				.tag("type", actionType)
				.tag("outcome", outcome)
				.register(registry)
				.increment();
			Timer.builder("batchharbor.actions.duration")
				.description("Duration of operator actions executed through BatchHarbor")
				.tag("type", actionType)
				.tag("outcome", outcome)
				.register(registry)
				.record(duration);
		}
	}

	private double stuckExecutions() {
		Counts counts = this.counts.get().value();
		return (counts != null) ? counts.stuck() : Double.NaN;
	}

	private double aliveNodes() {
		Counts counts = this.counts.get().value();
		return (counts != null) ? counts.alive() : Double.NaN;
	}

	@Override
	public void destroy() {
		this.counts.close();
	}

	private record Counts(long stuck, long alive) {
	}

}
