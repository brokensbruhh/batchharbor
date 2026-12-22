package io.github.brokensbruhh.batchharbor.demo;

import java.util.concurrent.atomic.AtomicInteger;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * A job that tests control from outside.
 */
@Configuration
class ProbeJob {

	/** Runs in Spring Batch between "is it already running?" and the new execution. */
	static volatile Runnable beforeCreate = () -> { };

	static volatile Runnable work = () -> { };

	static final AtomicInteger runs = new AtomicInteger();

	static void reset() {
		beforeCreate = () -> { };
		work = () -> { };
		runs.set(0);
	}

	@Bean
	Job probe(JobRepository jobRepository, PlatformTransactionManager transactionManager) {
		return new JobBuilder("probe", jobRepository).validator((parameters) -> beforeCreate.run())
			.start(new StepBuilder("probeStep", jobRepository).tasklet((contribution, context) -> {
				runs.incrementAndGet();
				work.run();
				return RepeatStatus.FINISHED;
			}, transactionManager).build())
			.build();
	}

	/** Never ends by itself and saves its progress all the time. */
	@Bean
	Job endless(JobRepository jobRepository, PlatformTransactionManager transactionManager) {
		return new JobBuilder("endless", jobRepository)
			.start(new StepBuilder("endlessStep", jobRepository).<Integer, Integer>chunk(1)
				.transactionManager(transactionManager)
				.reader(runs::incrementAndGet)
				.writer((chunk) -> { })
				.build())
			.build();
	}

}
