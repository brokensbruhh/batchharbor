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

	private volatile @Nullable ScheduledExecutorService scheduler;

	private volatile @Nullable Instant lastBeatAt;

	private volatile @Nullable String lastError;

	public NodeHeartbeat(NodeRepository repository, Duration interval) {
		this.repository = repository;
		this.interval = interval;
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
		try {
			this.repository.heartbeat(this.nodeId, this.hostName);
			this.lastBeatAt = Instant.now();
			this.lastError = null;
		}
		catch (RuntimeException ex) {
			String message = ex.getMessage();
			this.lastError = (message != null && !message.isBlank()) ? message : ex.getClass().getSimpleName();
			// Monitoring must never break the application, and an exception would cancel the schedule.
			logger.warn("BatchHarbor heartbeat failed: " + this.lastError);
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

	private static String resolveHostName() {
		try {
			return InetAddress.getLocalHost().getHostName();
		}
		catch (UnknownHostException ex) {
			return "unknown";
		}
	}

}
