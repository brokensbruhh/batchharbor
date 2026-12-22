package io.github.brokensbruhh.batchharbor.demo;

import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * On a node with demo.crash-at-order set, the JVM dies in the middle of this job. The
 * setting belongs to the node, not to the job, so a restart on another node succeeds.
 */
@Configuration
class SettleOrdersJob {

	static final int CRASH_EXIT_CODE = 137;

	private static final int CHUNK_SIZE = 5;

	@Bean
	Job settleOrders(JobRepository jobRepository, Step settle) {
		return new JobBuilder("settleOrders", jobRepository).start(settle).build();
	}

	@Bean
	Step settle(JobRepository jobRepository, PlatformTransactionManager transactionManager, NumberReader orderReader,
			ItemProcessor<Long, Long> orderProcessor, ItemWriter<Long> orderWriter) {
		return new StepBuilder("settle", jobRepository).<Long, Long>chunk(CHUNK_SIZE)
			.transactionManager(transactionManager)
			.reader(orderReader)
			.processor(orderProcessor)
			.writer(orderWriter)
			.build();
	}

	@Bean
	@StepScope
	NumberReader orderReader(@Value("#{jobParameters['total']}") long total) {
		return new NumberReader(total);
	}

	@Bean
	@StepScope
	ItemProcessor<Long, Long> orderProcessor(@Value("#{jobParameters['delayMs']}") long delayMs,
			@Value("${demo.crash-at-order:0}") long crashAtOrder) {
		return (order) -> {
			Thread.sleep(delayMs);
			if (order == crashAtOrder) {
				Runtime.getRuntime().halt(CRASH_EXIT_CODE);
			}
			return order;
		};
	}

	@Bean
	@StepScope
	ItemWriter<Long> orderWriter(JdbcTemplate jdbc, @Value("#{jobParameters['batch']}") String batch) {
		return (chunk) -> jdbc.batchUpdate("INSERT INTO DEMO_SETTLED_ORDER (BATCH_NAME, ORDER_NO) VALUES (?, ?)",
				chunk.getItems().stream().map((order) -> new Object[] { batch, order }).toList());
	}

}
