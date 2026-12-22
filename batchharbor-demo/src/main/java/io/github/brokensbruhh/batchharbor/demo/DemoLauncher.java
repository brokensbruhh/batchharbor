package io.github.brokensbruhh.batchharbor.demo;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobExecutionException;
import org.springframework.batch.core.job.parameters.InvalidJobParametersException;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.stereotype.Component;

/**
 * Starts new job instances. Spring Batch creates them in a SERIALIZABLE transaction, so when
 * two nodes start any jobs at the same moment, PostgreSQL may reject one of them.
 */
@Component
class DemoLauncher {

	private static final int MAX_ATTEMPTS = 10;

	private final JobOperator jobOperator;

	private final JobRepository jobRepository;

	DemoLauncher(JobOperator jobOperator, JobRepository jobRepository) {
		this.jobOperator = jobOperator;
		this.jobRepository = jobRepository;
	}

	JobExecution start(Job job, JobParameters parameters)
			throws JobExecutionException, InvalidJobParametersException, InterruptedException {
		for (int attempt = 1;; attempt++) {
			try {
				return this.jobOperator.start(job, parameters);
			}
			catch (ConcurrencyFailureException ex) {
				// The instance and its execution are created together. If the instance exists, the job
				// has already run and must not be started again.
				boolean created = this.jobRepository.getJobInstance(job.getName(), parameters) != null;
				if (created || attempt == MAX_ATTEMPTS) {
					throw ex;
				}
				Thread.sleep(20L * attempt);
			}
		}
	}

}
