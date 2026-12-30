package io.github.brokensbruhh.batchharbor.node;

import java.net.InetAddress;
import java.net.UnknownHostException;
import java.time.Duration;
import java.time.Instant;
import java.util.UUID;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.context.SmartLifecycle;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.jdbc.BadSqlGrammarException;
import org.springframework.transaction.TransactionException;

/**
 * Tells other nodes that this JVM is alive. Starts before anything else in the context and
 * stops last, so that a job never runs without a heartbeat.
 */
public class NodeHeartbeat implements SmartLifecycle {

	private static final Log logger = LogFactory.getLog(NodeHeartbeat.class);

	private final String nodeId = UUID.randomUUID().toString();

	private final String hostName = resolveHostName();

	private final NodeRepository repository;

	private final Duration interval;

	private final Duration staleAfter;

	private final @Nullable Fallback fallback;

	private volatile @Nullable ScheduledExecutorService scheduler;

	private final Outages outages;

	private volatile @Nullable Instant lastBeatAt;

	private volatile @Nullable String lastError;

	public NodeHeartbeat(NodeRepository repository, Duration interval, Duration staleAfter) {
		this(repository, interval, staleAfter, null);
	}

	/**
	 * @param staleAfter silence after which a node is considered dead
	 * @param fallback used when the repository gets no connection or a broken one
	 */
	public NodeHeartbeat(NodeRepository repository, Duration interval, Duration staleAfter,
			@Nullable Fallback fallback) {
		this.repository = repository;
		this.interval = interval;
		this.staleAfter = staleAfter;
		this.outages = new Outages(staleAfter);
		this.fallback = fallback;
	}

	public String nodeId() {
		return this.nodeId;
	}

	public @Nullable Instant lastBeatAt() {
		return this.lastBeatAt;
	}

	public @Nullable String lastError() {
		return this.lastError;
	}

	public Duration staleAfter() {
		return this.staleAfter;
	}

	/**
	 * How long a node may be silent now before it is considered dead: {@code staleAfter} plus the
	 * time when the database did not let even this node write.
	 */
	public Duration allowedSilence() {
		return this.outages.allowedSilence(System.nanoTime());
	}

	@Override
	public synchronized void start() {
		if (this.scheduler != null) {
			return;
		}
		beat();
		this.scheduler = Executors.newSingleThreadScheduledExecutor((task) -> {
			Thread thread = new Thread(task, "batchharbor-heartbeat");
			thread.setDaemon(true);
			return thread;
		});
		this.scheduler.scheduleWithFixedDelay(this::beat, this.interval.toMillis(), this.interval.toMillis(),
				TimeUnit.MILLISECONDS);
	}

	private void beat() {
		long start = System.nanoTime();
		try {
			send(start);
			this.outages.ended(System.nanoTime());
			Instant now = Instant.now();
			checkSilence(now);
			this.lastBeatAt = now;
			this.lastError = null;
		}
		catch (Throwable ex) {
			this.lastError = reasonOf(ex);
			failed(start);
			// Any uncaught throwable, including an Error, cancels the scheduled task.
			logger.warn("BatchHarbor heartbeat failed: " + this.lastError + ((ex instanceof BadSqlGrammarException)
					? ". If BatchHarbor has no tables yet, set batchharbor.schema.initialize=true or run the script"
							+ " from the README. If they have another prefix, set batchharbor.schema.table-prefix"
					: ""));
		}
	}

	private void checkSilence(Instant now) {
		Instant last = this.lastBeatAt;
		if (last != null && Duration.between(last, now).compareTo(allowedSilence()) > 0) {
			logger.warn("BatchHarbor sent no heartbeat for " + Duration.between(last, now).toSeconds()
					+ " seconds, so other nodes could consider this one dead. If this happens again, increase"
					+ " batchharbor.heartbeat.stale-after (" + this.staleAfter + ")");
		}
	}

	private void failed(long start) {
		// If it has never worked, the user of the database probably has no right to write.
		if (this.lastBeatAt != null) {
			this.outages.failed(start);
		}
	}

	private void send(long start) {
		try {
			this.repository.heartbeat(this.nodeId, this.hostName);
		}
		catch (TransactionException | DataAccessResourceFailureException | RecoverableDataAccessException ex) {
			// Without the database a direct connection may take longer than the others may be silent.
			failed(start);
			// There is no connection, or it broke. stop() interrupts a thread that waits for one.
			if (this.fallback == null || Thread.currentThread().isInterrupted()
					|| !this.fallback.heartbeat(this.nodeId, this.hostName)) {
				throw ex;
			}
			this.outages.forget(start);
			logger.warn("BatchHarbor could not use the connection pool and sent the heartbeat over a direct connection: "
					+ ex.getMostSpecificCause().getMessage());
		}
	}

	@Override
	public synchronized void stop() {
		if (this.scheduler != null) {
			this.scheduler.shutdownNow();
			this.scheduler = null;
		}
	}

	@Override
	public boolean isRunning() {
		return this.scheduler != null;
	}

	@Override
	public int getPhase() {
		return Integer.MIN_VALUE;
	}

	/** Spring names a bad statement, but what is wrong with it is known only to the driver. */
	static String reasonOf(Throwable ex) {
		Throwable cause = (ex instanceof BadSqlGrammarException badSql) ? badSql.getMostSpecificCause() : ex;
		String message = cause.getMessage();
		// The second line of PostgreSQL is a position in the statement.
		return (message != null && !message.isBlank()) ? message.strip().lines().findFirst().orElseThrow()
				: cause.getClass().getSimpleName();
	}

	private static String resolveHostName() {
		try {
			return InetAddress.getLocalHost().getHostName();
		}
		catch (UnknownHostException ex) {
			return "unknown";
		}
	}

	/** Sends a heartbeat without the connection pool of the application. */
	@FunctionalInterface
	public interface Fallback {

		/** Returns false if there is no other way to connect. */
		boolean heartbeat(String nodeId, String hostName);

	}

}
