package io.github.brokensbruhh.batchharbor.action;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;

import io.github.brokensbruhh.batchharbor.node.JobStarts;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.context.SmartLifecycle;

/**
 * Stops the jobs of this JVM when the application shuts down and waits until they save their
 * position. Otherwise the database connection disappears in the middle of a chunk and the
 * executions stay STARTED forever.
 */
public class GracefulStop implements SmartLifecycle {

	static final String USER = "BatchHarbor";

	private static final Log logger = LogFactory.getLog(GracefulStop.class);

	private static final long POLL_MILLIS = 100;

	private static final Duration RETRY_AFTER = Duration.ofSeconds(1);

	private final ActionService actions;

	private final JobStarts jobs;

	private final boolean allJobs;

	private final Duration timeout;

	private volatile boolean running;

	/**
	 * @param allJobs whether to stop every job of this JVM or only those that BatchHarbor restarted
	 * @param timeout how long to wait for the jobs
	 */
	public GracefulStop(ActionService actions, JobStarts jobs, boolean allJobs, Duration timeout) {
		this.actions = actions;
		this.jobs = jobs;
		this.allJobs = allJobs;
		this.timeout = timeout;
	}

	@Override
	public void start() {
		this.actions.acceptRestarts();
		this.running = true;
	}

	@Override
	public void stop() {
		stop(() -> { });
	}

	/** Does not block, because thread pools stop in the same phase and must hear about it too. */
	@Override
	public void stop(Runnable callback) {
		this.running = false;
		this.actions.refuseRestarts();
		// Separate threads: a request to a dead database may hang longer than the timeout.
		Thread stopping = daemon("batchharbor-graceful-stop", this::stopJobs);
		daemon("batchharbor-graceful-stop-timeout", () -> {
			try {
				stopping.join(this.timeout.toMillis());
				Set<Long> left = left();
				if (!left.isEmpty()) {
					logger.warn("Job executions " + left + " did not stop within " + this.timeout.toSeconds()
							+ " s, the application shuts down without them");
				}
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			finally {
				stopping.interrupt();
				callback.run();
			}
		});
	}

	private static Thread daemon(String name, Runnable task) {
		Thread thread = new Thread(task, name);
		thread.setDaemon(true);
		thread.start();
		return thread;
	}

	private void stopJobs() {
		Map<Long, Long> nextAttempts = new HashMap<>();
		try {
			// A job may still start while the others are stopping.
			for (Set<Long> left = left(); !left.isEmpty(); left = left()) {
				for (long id : left) {
					Long nextAttempt = nextAttempts.get(id);
					if (nextAttempt == null || System.nanoTime() - nextAttempt >= 0) {
						boolean done = requestStop(id);
						nextAttempts.put(id, System.nanoTime() + (done ? this.timeout : RETRY_AFTER).toNanos());
					}
				}
				Thread.sleep(POLL_MILLIS);
			}
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}

	private Set<Long> left() {
		Set<Long> left = new TreeSet<>();
		for (Map.Entry<Long, Boolean> job : this.jobs.running().entrySet()) {
			if (this.allJobs || job.getValue()) {
				left.add(job.getKey());
			}
		}
		return left;
	}

	/** Goes the same way as the button in the console: same rules, same lock, same journal. */
	private boolean requestStop(long id) {
		try {
			logger.info("The application is shutting down, stopping job execution " + id);
			this.actions.execute(new ActionRequest(UUID.randomUUID().toString(), id, ActionType.STOP, USER,
					"The application is shutting down", null));
			return true;
		}
		catch (ActionRejectedException ex) {
			// Already finishing or locked by a concurrent action.
			logger.info("Job execution " + id + " was not stopped: " + ex.getMessage());
		}
		catch (RuntimeException ex) {
			logger.warn("Could not stop job execution " + id, ex);
		}
		return false;
	}

	@Override
	public boolean isRunning() {
		return this.running;
	}

	/** Together with the thread pools, before the web server, the heartbeat and the database. */
	@Override
	public int getPhase() {
		return DEFAULT_PHASE;
	}

}
