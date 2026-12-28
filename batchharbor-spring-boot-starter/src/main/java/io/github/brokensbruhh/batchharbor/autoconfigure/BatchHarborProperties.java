package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.time.Duration;
import java.time.ZoneId;
import java.util.List;
import java.util.regex.Pattern;

import org.jspecify.annotations.Nullable;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/**
 * BatchHarbor settings.
 *
 * @param enabled Whether BatchHarbor is active
 * @param path Where the console is served, relative to the context path
 * @param viewerRole Role required for read access when Spring Security is configured;
 * the operator role also grants read access
 * @param timeZone Time zone of the JVMs that run the jobs, by default the zone of this JVM.
 * Spring Batch stores local time without a zone
 * @param schema Database schema settings
 * @param heartbeat Node heartbeat settings
 * @param actions Settings of operations on jobs
 * @param shutdown What happens to running jobs when the application stops
 * @param cleanup Deletion of old rows of BatchHarbor
 * @param masking Which values to hide
 */
@ConfigurationProperties("batchharbor")
public record BatchHarborProperties(@DefaultValue("true") boolean enabled, @DefaultValue("/batchharbor") String path,
		@DefaultValue("BATCHHARBOR_VIEWER") String viewerRole, @Nullable ZoneId timeZone, @DefaultValue Schema schema, @DefaultValue Heartbeat heartbeat,
		@DefaultValue Actions actions, @DefaultValue Shutdown shutdown, @DefaultValue Cleanup cleanup,
		@DefaultValue Masking masking) {

	private static final Pattern VALID_PATH = Pattern.compile("(/[A-Za-z0-9._~-]+)+");

	public BatchHarborProperties {
		if (!VALID_PATH.matcher(path).matches()) {
			throw new IllegalArgumentException("Invalid batchharbor.path '" + path
					+ "': it must start with '/', must not end with '/' and must not be the root");
		}
	}

	/**
	 * @param initialize Whether to create the BatchHarbor tables on startup
	 * @param tablePrefix Prefix of the BatchHarbor tables. By default, they are next to the tables of Spring
	 * Batch: with BATCH_ it is BATCHHARBOR_, with ORDERS.BATCH_ it is ORDERS.BATCHHARBOR_
	 */
	public record Schema(@DefaultValue("false") boolean initialize, @Nullable String tablePrefix) {
	}

	/**
	 * @param interval How often a node reports that it is alive
	 * @param staleAfter Silence after which a node is considered dead. Must be the same on all nodes
	 */
	public record Heartbeat(@DefaultValue("10s") Duration interval, @DefaultValue("60s") Duration staleAfter) {

		public Heartbeat {
			if (interval.toMillis() < 1) {
				throw new IllegalArgumentException("batchharbor.heartbeat.interval must be positive, not " + interval);
			}
			// Otherwise a live node looks dead between two heartbeats, and its jobs could be started again.
			if (staleAfter.compareTo(interval.multipliedBy(2)) < 0) {
				throw new IllegalArgumentException("batchharbor.heartbeat.stale-after (" + staleAfter
						+ ") must be at least twice batchharbor.heartbeat.interval (" + interval + ")");
			}
		}

		/** A heartbeat that hangs has to fail and be sent again before the node looks dead. */
		Duration queryTimeout() {
			return Duration.ofSeconds(Math.max(1, Math.min(10, this.staleAfter.toSeconds() / 6)));
		}

	}

	/**
	 * @param enabled Whether jobs can be controlled from the console. Requires Spring Security
	 * @param role Role that a user needs to control jobs
	 * @param poolSize How many restarted jobs may run on this node at the same time
	 */
	public record Actions(@DefaultValue("false") boolean enabled, @DefaultValue("BATCHHARBOR_OPERATOR") String role,
			@DefaultValue("4") int poolSize) {

		public Actions {
			if (poolSize < 1) {
				throw new IllegalArgumentException("batchharbor.actions.pool-size must be at least 1, not " + poolSize);
			}
		}

	}

	/**
	 * @param stopJobs Whether to stop all jobs of the application when it shuts down, so that they
	 * can be restarted from the same place. Jobs restarted from the console are always stopped
	 * @param timeout How long to wait for running jobs to stop. Should be shorter than
	 * spring.lifecycle.timeout-per-shutdown-phase and the container grace period
	 */
	public record Shutdown(@DefaultValue("false") boolean stopJobs, @DefaultValue("20s") Duration timeout) {

		public Shutdown {
			if (timeout.toMillis() < 1) {
				throw new IllegalArgumentException(
						"batchharbor.shutdown.timeout must be at least one millisecond, not " + timeout);
			}
		}

	}

	/**
	 * @param enabled Whether to delete rows about old nodes and deleted executions
	 * @param retention How long to keep them after the last heartbeat of the node
	 */
	public record Cleanup(@DefaultValue("true") boolean enabled, @DefaultValue("30d") Duration retention) {

		public Cleanup {
			if (retention.compareTo(Duration.ofDays(1)) < 0) {
				throw new IllegalArgumentException(
						"batchharbor.cleanup.retention must be at least one day, not " + retention);
			}
		}

	}

	/**
	 * @param additionalKeys Parts of parameter names whose values are hidden, in addition to
	 * password, secret, token, key and similar
	 */
	public record Masking(@DefaultValue List<String> additionalKeys) {
	}

}
