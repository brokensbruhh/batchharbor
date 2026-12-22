package io.github.brokensbruhh.batchharbor.web;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

@Configuration
class TestJobs {

	@Bean
	Job good(JobRepository jobRepository, PlatformTransactionManager transactionManager) {
		return new JobBuilder("good", jobRepository)
			.start(new StepBuilder("work", jobRepository)
				.tasklet((contribution, context) -> RepeatStatus.FINISHED, transactionManager)
				.build())
			.build();
	}

	/** Puts the value of a sensitive parameter and another password into the error. */
	@Bean
	Job leaking(JobRepository jobRepository, PlatformTransactionManager transactionManager) {
		return new JobBuilder("leaking", jobRepository)
			.start(new StepBuilder("connect", jobRepository).tasklet((contribution, context) -> {
				Object token = context.getStepContext().getJobParameters().get("apiToken");
				throw new IllegalStateException("Bank rejected " + token + " with password=hunter2");
			}, transactionManager).build())
			.build();
	}

}
