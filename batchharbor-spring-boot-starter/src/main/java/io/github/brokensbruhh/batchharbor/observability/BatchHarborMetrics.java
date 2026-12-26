package io.github.brokensbruhh.batchharbor.observability;

import java.time.Clock;
import java.time.Duration;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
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

import org.springframework.beans.factory.DisposableBean;

/**
 * Exposes BatchHarbor gauges and action counters/timers to Micrometer.
 */
public class BatchHarborMetrics implements MeterBinder, ActionService.ActionListener, DisposableBean {

	private static final Log logger = LogFactory.getLog(BatchHarborMetrics.class);

	private static final Timing DEFAULT_TIMING = new Timing(Duration.ofSeconds(5), Duration.ofSeconds(1),
			Duration.ofMinutes(1));

	private final ExecutionQueryRepository queries;

	private final NodeRepository nodes;

	private final @Nullable IntSupplier openStreams;

	private final Duration staleAfter;

	private final Set<MeterRegistry> registries = ConcurrentHashMap.newKeySet();

	private final Timing timing;

	/** Only this thread waits for the database. */
	private final ThreadPoolExecutor reader;

	private @Nullable Reading reading;

	private volatile @Nullable Snapshot last;

	public BatchHarborMetrics(ExecutionQueryRepository queries, NodeRepository nodes,
			@Nullable IntSupplier openStreams, Duration staleAfter) {
		this(queries, nodes, openStreams, staleAfter, DEFAULT_TIMING);
	}

	BatchHarborMetrics(ExecutionQueryRepository queries, NodeRepository nodes, @Nullable IntSupplier openStreams,
			Duration staleAfter, Timing timing) {
		this.queries = queries;
		this.nodes = nodes;
		this.openStreams = openStreams;
		this.staleAfter = staleAfter;
		this.timing = timing;
		this.reader = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), (task) -> {
			Thread thread = new Thread(task, "batchharbor-metrics");
			thread.setDaemon(true);
			return thread;
		});
		this.reader.allowCoreThreadTimeOut(true);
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
		Snapshot snapshot = snapshot();
		return (snapshot != null) ? snapshot.stuck() : Double.NaN;
	}

	private double aliveNodes() {
		Snapshot snapshot = snapshot();
		return (snapshot != null) ? snapshot.alive() : Double.NaN;
	}

	/**
	 * Waits only a little for the database: a connection pool may make its callers wait for 30
	 * seconds, and by then Prometheus would have lost all metrics of the application.
	 */
	private @Nullable Snapshot snapshot() {
		Reading reading = reading();
		long left = this.timing.patience().toNanos() - (System.nanoTime() - reading.startedAt());
		try {
			reading.result().get(Math.max(left, 0), TimeUnit.NANOSECONDS);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
		catch (TimeoutException | ExecutionException ex) {
			logger.debug("BatchHarbor has no new metrics yet", ex);
		}
		Snapshot last = this.last;
		boolean usable = last != null && last.valid()
				&& System.nanoTime() - last.readAt() < this.timing.maxAge().toNanos();
		return usable ? last : null;
	}

	/** The current reading, or a new one if the last values are old. */
	private synchronized Reading reading() {
		Reading current = this.reading;
		Snapshot last = this.last;
		if (current != null && (!current.result().isDone()
				|| (last != null && System.nanoTime() - last.readAt() < this.timing.ttl().toNanos()))) {
			return current;
		}
		CompletableFuture<Void> result = new CompletableFuture<>();
		try {
			this.reader.execute(() -> {
				this.last = read();
				result.complete(null);
			});
		}
		catch (RejectedExecutionException ex) {
			// Shutting down.
			result.complete(null);
		}
		Reading started = new Reading(result, System.nanoTime());
		this.reading = started;
		return started;
	}

	private Snapshot read() {
		try {
			return new Snapshot(this.queries.countStuck(), this.nodes.countLiveNodes(this.staleAfter), true,
					System.nanoTime());
		}
		catch (RuntimeException | Error ex) {
			logger.debug("BatchHarbor could not read metric gauges", ex);
			return new Snapshot(0L, 0L, false, System.nanoTime());
		}
	}

	@Override
	public void destroy() {
		this.reader.shutdownNow();
	}

	/**
	 * @param ttl how long the values are used without a new reading
	 * @param patience how long a caller waits for a reading
	 * @param maxAge how long the last values are shown while a reading takes longer than that
	 */
	record Timing(Duration ttl, Duration patience, Duration maxAge) {
	}

	private record Reading(CompletableFuture<Void> result, long startedAt) {
	}

	private record Snapshot(long stuck, long alive, boolean valid, long readAt) {
	}

}
