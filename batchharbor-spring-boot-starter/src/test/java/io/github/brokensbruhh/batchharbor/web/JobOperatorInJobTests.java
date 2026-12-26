package io.github.brokensbruhh.batchharbor.web;

import java.util.UUID;

import io.github.brokensbruhh.batchharbor.action.ActionRecord;
import io.github.brokensbruhh.batchharbor.action.ActionRequest;
import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.ActionStatus;
import io.github.brokensbruhh.batchharbor.action.ActionType;
import org.junit.jupiter.api.Test;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Lazy;
import org.springframework.transaction.PlatformTransactionManager;

import static org.assertj.core.api.Assertions.assertThat;

/** A job may start other jobs, so it needs the operator that needs all jobs. */
class JobOperatorInJobTests extends AbstractConsoleTests {

	@Autowired
	private Job direct;

	@Autowired
	private Job lazy;

	@Autowired
	private ActionService actions;

	private ActionRecord restart(Job job) throws Exception {
		long failed = run(job, new JobParameters()).getId();
		return this.actions
			.execute(new ActionRequest(UUID.randomUUID().toString(), failed, ActionType.RESTART, "anna", null, null));
	}

	@Test
	void explainsWhySpringBatchDoesNotKnowTheJob() throws Exception {
		ActionRecord restart = restart(this.direct);
		assertThat(restart.status()).isEqualTo(ActionStatus.REJECTED);
		assertThat(restart.message()).contains("inject it with @Lazy");
	}

	@Test
	void restartsTheJobIfTheOperatorIsLazy() throws Exception {
		assertThat(restart(this.lazy).status()).isEqualTo(ActionStatus.SUCCEEDED);
	}

	@Configuration
	@EnableAutoConfiguration
	@Import(TestJobs.class)
	static class Application {

		@Bean
		Job direct(JobRepository jobRepository, PlatformTransactionManager transactions, JobOperator jobOperator) {
			return job("direct", jobRepository, transactions, jobOperator);
		}

		@Bean
		Job lazy(JobRepository jobRepository, PlatformTransactionManager transactions,
				@Lazy JobOperator jobOperator) {
			return job("lazy", jobRepository, transactions, jobOperator);
		}

		private static Job job(String name, JobRepository jobRepository, PlatformTransactionManager transactions,
				JobOperator jobOperator) {
			return new JobBuilder(name, jobRepository)
				.start(new StepBuilder("work", jobRepository).tasklet((contribution, context) -> {
					throw new IllegalStateException("No connection to " + jobOperator.getClass().getSimpleName());
				}, transactions).build())
				.build();
		}

	}

}
