package io.github.brokensbruhh.batchharbor.demo;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Always succeeds.
 */
@Configuration
class CleanupJob {

	@Bean
	Job cleanup(JobRepository jobRepository, Step deleteOldFiles) {
		return new JobBuilder("cleanup", jobRepository).start(deleteOldFiles).build();
	}

	@Bean
	Step deleteOldFiles(JobRepository jobRepository, PlatformTransactionManager transactionManager) {
		return new StepBuilder("deleteOldFiles", jobRepository)
			.tasklet((contribution, context) -> RepeatStatus.FINISHED, transactionManager)
			.build();
	}

}
