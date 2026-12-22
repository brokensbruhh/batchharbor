package io.github.brokensbruhh.batchharbor.query;

import java.time.Duration;
import java.time.Instant;

import org.jspecify.annotations.Nullable;

/**
 * One row of the execution list.
 *
 * @param endedAt null while the execution is not really over, even if END_TIME is set
 * @param duration time spent so far or in total, null if it is not known
 * @param node null if BatchHarbor did not see the execution start
 */
public record ExecutionSummary(long id, long instanceId, String jobName, ExecutionState state,
		@Nullable Instant startedAt, @Nullable Instant endedAt, @Nullable Duration duration, @Nullable Node node) {

	/**
	 * The node that runs or ran the execution.
	 */
	public record Node(String hostName, Instant lastHeartbeatAt) {
	}

}
