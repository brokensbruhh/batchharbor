package io.github.brokensbruhh.batchharbor.observability;

import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

/**
 * Keeps the last answer of the database, so that nobody has to wait long for a new one. A
 * connection pool may make its callers wait for 30 seconds, and by then Prometheus would have
 * lost all metrics of the application, and Kubernetes would have given up on a health check.
 */
final class CachedQuery<T> {

	private static final Log logger = LogFactory.getLog(CachedQuery.class);

	private final Supplier<T> query;

	private final Timing timing;

	/** Only this thread waits for the database. */
	private final ThreadPoolExecutor reader;

	private @Nullable Reading reading;

	private volatile @Nullable Known<T> value;

	private volatile @Nullable Known<Throwable> error;

	CachedQuery(String threadName, Supplier<T> query, Timing timing) {
		this.query = query;
		this.timing = timing;
		this.reader = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(), (task) -> {
			Thread thread = new Thread(task, threadName);
			thread.setDaemon(true);
			return thread;
		});
		this.reader.allowCoreThreadTimeOut(true);
	}

	/** Starts a new reading if the last answer is old, but does not wait for it. */
	void refresh() {
		reading();
	}

	Answer<T> get() {
		Reading reading = reading();
		long left = this.timing.patience().toNanos() - (System.nanoTime() - reading.startedAt());
		try {
			reading.endedAt().get(Math.max(left, 0), TimeUnit.NANOSECONDS);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
		catch (TimeoutException | ExecutionException ex) {
			logger.debug("The database has not answered yet");
		}
		return new Answer<>(recent(this.value), recent(this.error));
	}

	private <V> @Nullable V recent(@Nullable Known<V> known) {
		return (known != null && System.nanoTime() - known.since() < this.timing.maxAge().toNanos()) ? known.what()
				: null;
	}

	/** The current reading, or a new one if the last answer is old. */
	private synchronized Reading reading() {
		Reading current = this.reading;
		if (current != null && (!current.endedAt().isDone()
				|| System.nanoTime() - current.endedAt().join() < this.timing.ttl().toNanos())) {
			return current;
		}
		Reading started = new Reading(System.nanoTime(), new CompletableFuture<>());
		try {
			this.reader.execute(() -> read(started));
		}
		catch (RejectedExecutionException ex) {
			// Shutting down.
			started.endedAt().complete(System.nanoTime());
		}
		this.reading = started;
		return started;
	}

	private void read(Reading reading) {
		try {
			this.value = new Known<>(this.query.get(), System.nanoTime());
			this.error = null;
		}
		catch (RuntimeException | Error ex) {
			logger.debug("BatchHarbor could not read from the database", ex);
			this.error = new Known<>(ex, System.nanoTime());
		}
		reading.endedAt().complete(System.nanoTime());
	}

	void close() {
		this.reader.shutdownNow();
	}

	/**
	 * @param ttl how long an answer is used without a new reading
	 * @param patience how long a caller waits for a reading
	 * @param maxAge how long the last answer is used if there is no new one
	 */
	record Timing(Duration ttl, Duration patience, Duration maxAge) {
	}

	/**
	 * @param value the last value that the database returned
	 * @param error why the last reading failed, or null if it did not
	 */
	record Answer<T>(@Nullable T value, @Nullable Throwable error) {
	}

	private record Reading(long startedAt, CompletableFuture<Long> endedAt) {
	}

	private record Known<T>(T what, long since) {
	}

}
