package io.github.brokensbruhh.batchharbor.query;

import java.util.EnumSet;
import java.util.Set;

import org.springframework.batch.core.BatchStatus;

/**
 * What a person should see. Unlike {@link BatchStatus}, it takes the node into account: a
 * crashed execution stays STARTED in the database, and an execution that is still finishing
 * its last chunk is already STOPPED there.
 */
public enum ExecutionState {

	RUNNING(BatchStatus.STARTING, BatchStatus.STARTED),

	/** A stop was requested, the node is still working. */
	STOPPING(BatchStatus.STOPPING, BatchStatus.STOPPED),

	/** The node died, or the job ended there, but Spring Batch could not save that. */
	STUCK(BatchStatus.STARTING, BatchStatus.STARTED, BatchStatus.STOPPING),

	COMPLETED(BatchStatus.COMPLETED),

	FAILED(BatchStatus.FAILED),

	STOPPED(BatchStatus.STOPPED),

	ABANDONED(BatchStatus.ABANDONED),

	UNKNOWN(BatchStatus.UNKNOWN);

	private final Set<BatchStatus> possibleStatuses;

	ExecutionState(BatchStatus first, BatchStatus... rest) {
		this.possibleStatuses = EnumSet.of(first, rest);
	}

	/** The values of the STATUS column this state can have. */
	Set<BatchStatus> possibleStatuses() {
		return this.possibleStatuses;
	}

	/** Whether a node is working on the execution right now. */
	public boolean isActive() {
		return this == RUNNING || this == STOPPING;
	}

}
