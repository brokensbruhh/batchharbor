package io.github.brokensbruhh.batchharbor.demo;

import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Long and harmless: something to watch and to stop.
 */
@Configuration
class BuildReportsJob {

	private static final int CHUNK_SIZE = 2;

	@Bean
	Job buildReports(JobRepository jobRepository, Step renderReports) {
		return new JobBuilder("buildReports", jobRepository).start(renderReports).build();
	}

	@Bean
	Step renderReports(JobRepository jobRepository, PlatformTransactionManager transactionManager,
			NumberReader reportReader, ItemProcessor<Long, Long> reportProcessor) {
		return new StepBuilder("renderReports", jobRepository).<Long, Long>chunk(CHUNK_SIZE)
			.transactionManager(transactionManager)
			.reader(reportReader)
			.processor(reportProcessor)
			.writer((chunk) -> {
			})
			.build();
	}

	@Bean
	@StepScope
	NumberReader reportReader(@Value("#{jobParameters['total']}") long total) {
		return new NumberReader(total);
	}

	@Bean
	@StepScope
	ItemProcessor<Long, Long> reportProcessor(@Value("#{jobParameters['delayMs']}") long delayMs) {
		return (report) -> {
			Thread.sleep(delayMs);
			return report;
		};
	}

}
