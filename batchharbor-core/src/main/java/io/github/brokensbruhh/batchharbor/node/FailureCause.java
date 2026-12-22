package io.github.brokensbruhh.batchharbor.node;

import java.util.stream.Collectors;

import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.core.NestedExceptionUtils;

/**
 * The root causes of a failed execution. Spring Batch keeps only the first 2500 characters
 * of the stack trace, which for a failed chunk contain nothing but the wrapper exception.
 */
final class FailureCause {

	static final int MAX_LENGTH = 2000;

	private FailureCause() {
	}

	static @Nullable String of(JobExecution jobExecution) {
		if (jobExecution.getStatus() == BatchStatus.STOPPED) {
			return null;
		}
		String causes = jobExecution.getAllFailureExceptions()
			.stream()
			.map(NestedExceptionUtils::getMostSpecificCause)
			.map((cause) -> cause.getClass().getSimpleName() + ": " + cause.getMessage())
			.distinct()
			.collect(Collectors.joining("\n"));
		if (causes.isEmpty()) {
			return null;
		}
		return (causes.length() > MAX_LENGTH) ? causes.substring(0, MAX_LENGTH) : causes;
	}

}
