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
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

/**
 * Exposes BatchHarbor gauges and action counters/timers to Micrometer.
 */
public class BatchHarborMetrics implements MeterBinder, ActionService.ActionListener {

	private static final Log logger = LogFactory.getLog(BatchHarborMetrics.class);

	private static final Duration CACHE_TTL = Duration.ofSeconds(5);

	private final ExecutionQueryRepository queries;

	private final NodeRepository nodes;

	private final @Nullable IntSupplier openStreams;

	private final Duration staleAfter;

	private final Set<MeterRegistry> registries = ConcurrentHashMap.newKeySet();

	private volatile @Nullable Snapshot cached;

	public BatchHarborMetrics(ExecutionQueryRepository queries, NodeRepository nodes,
			@Nullable IntSupplier openStreams, Duration staleAfter) {
		this.queries = queries;
		this.nodes = nodes;
		this.openStreams = openStreams;
		this.staleAfter = staleAfter;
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
			.description("Job executions whose node stopped sending heartbeats")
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
		Snapshot snapshot = snapshot();
		return (snapshot != null) ? snapshot.stuck() : Double.NaN;
	}

	private double aliveNodes() {
		Snapshot snapshot = snapshot();
		return (snapshot != null) ? snapshot.alive() : Double.NaN;
	}

	private @Nullable Snapshot snapshot() {
		long now = System.nanoTime();
		Snapshot current = this.cached;
		if (current != null && now - current.readAtNanos() < CACHE_TTL.toNanos()) {
			return current.valid() ? current : null;
		}
		synchronized (this) {
			now = System.nanoTime();
			current = this.cached;
			if (current != null && now - current.readAtNanos() < CACHE_TTL.toNanos()) {
				return current.valid() ? current : null;
			}
			try {
				long stuck = this.queries.countStuck();
				long alive = this.nodes.countLiveNodes(this.staleAfter);
				Snapshot fresh = new Snapshot(stuck, alive, true, System.nanoTime());
				this.cached = fresh;
				return fresh;
			}
			catch (RuntimeException ex) {
				logger.debug("BatchHarbor could not read metric gauges", ex);
				this.cached = new Snapshot(0L, 0L, false, System.nanoTime());
				return null;
			}
		}
	}

	private record Snapshot(long stuck, long alive, boolean valid, long readAtNanos) {
	}

}
