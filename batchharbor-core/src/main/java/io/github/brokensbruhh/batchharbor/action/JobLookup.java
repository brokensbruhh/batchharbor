package io.github.brokensbruhh.batchharbor.action;

import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.job.Job;

/**
 * Finds a job of this application by its name.
 */
@FunctionalInterface
public interface JobLookup {

	@Nullable Job find(String jobName);

}
