package io.github.brokensbruhh.batchharbor.query;

import java.util.List;
import java.util.Map;

/**
 * What an operator sees first. All parts show the same moment.
 *
 * @param counts executions by state, unfinished ones of any age
 * @param jobs every job with its latest execution
 * @param recent the newest executions
 * @param stuck stuck executions of any age, newest first
 */
public record Dashboard(Map<ExecutionState, Long> counts, List<ExecutionSummary> jobs, Page<ExecutionSummary> recent,
		List<ExecutionSummary> stuck) {
}
