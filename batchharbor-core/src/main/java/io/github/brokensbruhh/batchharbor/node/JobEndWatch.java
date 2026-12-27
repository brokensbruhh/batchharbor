package io.github.brokensbruhh.batchharbor.node;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.context.SmartLifecycle;

/**
 * Records the node and the end of jobs when {@link NodeTrackingListener} could not do it in time.
 * Spring Batch does not call afterJob if it fails to save the end of the job.
 */
public class JobEndWatch implements SmartLifecycle {

	private static final Log logger = LogFactory.getLog(JobEndWatch.class);

	private final NodeTrackingListener listener;

	private final Duration interval;

	private final Duration patience;

	private volatile @Nullable ScheduledExecutorService scheduler;

	/**
	 * @param patience how long Spring Batch may wait for the database to save the end of a job
	 */
	public JobEndWatch(NodeTrackingListener listener, Duration interval, Duration patience) {
		this.listener = listener;
		this.interval = interval;
		this.patience = patience;
	}

	/** Has its own thread: waiting for a connection here must not delay the heartbeat. */
	@Override
	public synchronized void start() {
		if (this.scheduler != null) {
			return;
		}
		this.scheduler = Executors.newSingleThreadScheduledExecutor((task) -> {
			Thread thread = new Thread(task, "batchharbor-job-end");
			thread.setDaemon(true);
			return thread;
		});
		this.scheduler.scheduleWithFixedDelay(this::check, this.interval.toMillis(), this.interval.toMillis(),
				TimeUnit.MILLISECONDS);
	}

	private void check() {
		try {
			this.listener.recordMissed(this.patience);
		}
		catch (Throwable ex) {
			// Any uncaught throwable cancels the scheduled task.
			logger.warn("BatchHarbor could not check the jobs of this node: " + ex);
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

}
