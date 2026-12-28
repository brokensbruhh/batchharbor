package io.github.brokensbruhh.batchharbor.query;

import java.time.Duration;
import java.time.Instant;
import java.util.List;

import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.BatchStatus;

/**
 * Everything about one execution.
 *
 * @param status status in the Spring Batch tables
 * @param failureCause root cause recorded by BatchHarbor, null if there is none
 * @param exitMessage beginning of the stack trace kept by Spring Batch, often without the
 * root cause
 * @param doneEarlier steps that this execution does not repeat, because an earlier one completed
 * them. Steps that it has not reached yet are here too
 * @param attempts the newest executions of the same job instance, newest first
 * @param attempt which attempt this execution is, starting from 1
 * @param attemptCount how many attempts there are, may be more than in the list
 */
public record ExecutionDetails(ExecutionSummary summary, BatchStatus status, @Nullable String exitCode,
		@Nullable String failureCause, @Nullable String exitMessage, List<Parameter> parameters, List<Step> steps,
		List<DoneStep> doneEarlier, List<ExecutionSummary> attempts, long attempt, long attemptCount) {

	/**
	 * A job parameter. Values are not masked here.
	 */
	public record Parameter(String name, String type, @Nullable String value, boolean identifying) {
	}

	/**
	 * A step completed by another execution of the same job instance.
	 */
	public record DoneStep(String name, long executionId) {
	}

	/**
	 * A step execution. Partitions are steps too, named {@code step:partition}.
	 */
	public record Step(long id, String name, String status, @Nullable String exitCode, @Nullable Instant startedAt,
			@Nullable Instant endedAt, @Nullable Duration duration, long readCount, long writeCount, long filterCount,
			long skipCount, long commitCount, long rollbackCount, @Nullable String exitMessage) {
	}

}
