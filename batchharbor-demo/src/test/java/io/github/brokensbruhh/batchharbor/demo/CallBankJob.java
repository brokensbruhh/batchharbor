package io.github.brokensbruhh.batchharbor.demo;

import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.batch.infrastructure.support.transaction.ResourcelessTransactionManager;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * One long tasklet without chunks. TEST_BANK_CALL stands for calls to an external system:
 * they are not rolled back and nothing prevents a duplicate.
 */
@Configuration
class CallBankJob {

	@Bean
	Job callBank(JobRepository jobRepository, Step callBankStep) {
		return new JobBuilder("callBank", jobRepository).start(callBankStep).build();
	}

	@Bean
	Step callBankStep(JobRepository jobRepository, Tasklet bankTasklet) {
		return new StepBuilder("callBankStep", jobRepository)
			.tasklet(bankTasklet, new ResourcelessTransactionManager())
			.build();
	}

	@Bean
	@StepScope
	Tasklet bankTasklet(JdbcTemplate jdbc, @Value("#{jobParameters['batch']}") String batch,
			@Value("#{jobParameters['total']}") long total, @Value("#{jobParameters['delayMs']}") long delayMs) {
		return (contribution, context) -> {
			for (long payment = 1; payment <= total; payment++) {
				jdbc.update("INSERT INTO TEST_BANK_CALL (BATCH_NAME, PAYMENT_NO) VALUES (?, ?)", batch, payment);
				Thread.sleep(delayMs);
			}
			return RepeatStatus.FINISHED;
		};
	}

}
