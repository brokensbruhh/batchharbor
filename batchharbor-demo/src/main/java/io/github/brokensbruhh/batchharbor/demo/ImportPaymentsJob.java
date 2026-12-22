package io.github.brokensbruhh.batchharbor.demo;

import java.util.Set;

import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Fails on a payment listed in DEMO_BROKEN_PAYMENT. Delete that row and restart: the job
 * continues where it stopped. DEMO_PAYMENT has a primary key, so processing a payment twice
 * fails loudly.
 */
@Configuration
class ImportPaymentsJob {

	@Bean
	Job importPayments(JobRepository jobRepository, Step checkFile, Step savePayments) {
		return new JobBuilder("importPayments", jobRepository).start(checkFile).next(savePayments).build();
	}

	@Bean
	Step checkFile(JobRepository jobRepository, PlatformTransactionManager transactionManager) {
		return new StepBuilder("checkFile", jobRepository)
			.tasklet((contribution, context) -> RepeatStatus.FINISHED, transactionManager)
			.build();
	}

	@Bean
	Step savePayments(JobRepository jobRepository, PlatformTransactionManager transactionManager,
			NumberReader paymentReader, ItemProcessor<Long, Long> paymentProcessor, ItemWriter<Long> paymentWriter,
			@Value("${demo.import.chunk-size}") int chunkSize) {
		return new StepBuilder("savePayments", jobRepository).<Long, Long>chunk(chunkSize)
			.transactionManager(transactionManager)
			.reader(paymentReader)
			.processor(paymentProcessor)
			.writer(paymentWriter)
			.build();
	}

	@Bean
	@StepScope
	NumberReader paymentReader(@Value("#{jobParameters['total']}") long total) {
		return new NumberReader(total);
	}

	@Bean
	@StepScope
	ItemProcessor<Long, Long> paymentProcessor(JdbcTemplate jdbc, @Value("#{jobParameters['batch']}") String batch,
			@Value("#{jobParameters['delayMs']}") long delayMs) {
		Set<Long> broken = Set.copyOf(jdbc
			.queryForList("SELECT PAYMENT_NO FROM DEMO_BROKEN_PAYMENT WHERE BATCH_NAME = ?", Long.class, batch));
		return (payment) -> {
			Thread.sleep(delayMs);
			if (broken.contains(payment)) {
				throw new IllegalStateException("Payment " + payment + " in " + batch + " has no IBAN");
			}
			return payment;
		};
	}

	@Bean
	@StepScope
	ItemWriter<Long> paymentWriter(JdbcTemplate jdbc, @Value("#{jobParameters['batch']}") String batch) {
		return (chunk) -> jdbc.batchUpdate("INSERT INTO DEMO_PAYMENT (BATCH_NAME, PAYMENT_NO) VALUES (?, ?)",
				chunk.getItems().stream().map((payment) -> new Object[] { batch, payment }).toList());
	}

}
