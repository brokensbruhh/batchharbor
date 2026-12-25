package io.github.brokensbruhh.batchharbor.node;

import java.util.List;
import java.util.stream.Collectors;

import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.core.NestedExceptionUtils;

/**
 * The root causes of a failed execution. Spring Batch keeps only the first 2500 characters
 * of the stack trace, which for a failed chunk contain nothing but the wrapper exception.
 */
final class FailureCause {

	static final int MAX_LENGTH = 2000;

	private FailureCause() {
	}

	static @Nullable String of(JobExecution jobExecution, SecretMasker masker) {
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
		// PostgreSQL does not accept NUL in text columns.
		String masked = masker.maskText(causes.replace("\0", ""), sensitiveValues(jobExecution.getJobParameters(), masker));
		if (masked == null) {
			return null;
		}
		return (masked.length() > MAX_LENGTH) ? masked.substring(0, MAX_LENGTH) : masked;
	}

	private static List<String> sensitiveValues(@Nullable JobParameters parameters, SecretMasker masker) {
		if (parameters == null) {
			return List.of();
		}
		return parameters.parameters()
			.stream()
			.filter((parameter) -> masker.isSensitive(parameter.name()) && parameter.value() != null)
			.map((parameter) -> String.valueOf(parameter.value()))
			.toList();
	}

}
