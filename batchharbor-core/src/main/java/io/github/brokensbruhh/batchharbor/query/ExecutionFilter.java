package io.github.brokensbruhh.batchharbor.query;

import java.time.Instant;
import java.util.Set;

import org.jspecify.annotations.Nullable;

/**
 * Which executions to list.
 *
 * @param jobName exact job name, or null for all jobs
 * @param states states to include, empty for all
 * @param createdFrom earliest creation time, inclusive
 * @param createdTo latest creation time, exclusive
 */
public record ExecutionFilter(@Nullable String jobName, Set<ExecutionState> states, @Nullable Instant createdFrom,
		@Nullable Instant createdTo) {

	public ExecutionFilter {
		states = Set.copyOf(states);
	}

	public static ExecutionFilter all() {
		return new ExecutionFilter(null, Set.of(), null, null);
	}

	public static ExecutionFilter ofStates(ExecutionState... states) {
		return new ExecutionFilter(null, Set.of(states), null, null);
	}

}
