package io.github.brokensbruhh.batchharbor.demo;

import java.util.HashMap;
import java.util.Map;

import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.infrastructure.item.ExecutionContext;
import org.springframework.batch.infrastructure.item.ItemProcessor;
import org.springframework.batch.infrastructure.item.ItemWriter;
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Jobs with four parallel partitions. Partition 1 is fast, the others are slow. TEST_ITEM has
 * no primary key, so lost and repeated work are both visible.
 */
@Configuration
class PartitionedJobs {

	static final int PARTITIONS = 4;

	private static Step partitioned(JobRepository jobRepository, String name, Step worker) {
		return new StepBuilder(name, jobRepository).partitioner(worker.getName(), (gridSize) -> partitions())
			.step(worker)
			.gridSize(PARTITIONS)
			.taskExecutor(new SimpleAsyncTaskExecutor("partition-"))
			.build();
	}

	private static Map<String, ExecutionContext> partitions() {
		Map<String, ExecutionContext> partitions = new HashMap<>();
		for (int number = 1; number <= PARTITIONS; number++) {
			ExecutionContext context = new ExecutionContext();
			context.putInt("number", number);
			partitions.put("p" + number, context);
		}
		return partitions;
	}

	@Bean
	Job partitionedChunks(JobRepository jobRepository, Step chunkWorker) {
		return new JobBuilder("partitionedChunks", jobRepository)
			.start(partitioned(jobRepository, "allChunks", chunkWorker))
			.build();
	}

	@Bean
	Step chunkWorker(JobRepository jobRepository, PlatformTransactionManager transactionManager,
			NumberReader partitionReader, ItemProcessor<Long, Long> partitionProcessor,
			ItemWriter<Long> partitionWriter) {
		return new StepBuilder("chunkWorker", jobRepository).<Long, Long>chunk(5)
			.transactionManager(transactionManager)
			.reader(partitionReader)
			.processor(partitionProcessor)
			.writer(partitionWriter)
			.build();
	}

	@Bean
	@StepScope
	NumberReader partitionReader(@Value("#{jobParameters['total']}") long total) {
		return new NumberReader(total);
	}

	@Bean
	@StepScope
	ItemProcessor<Long, Long> partitionProcessor(@Value("#{jobParameters['delayMs']}") long delayMs,
			@Value("#{stepExecutionContext['number']}") int number) {
		return (item) -> {
			Thread.sleep((number == 1) ? 0 : delayMs);
			return item;
		};
	}

	@Bean
	@StepScope
	ItemWriter<Long> partitionWriter(JdbcTemplate jdbc, @Value("#{jobParameters['batch']}") String batch,
			@Value("#{stepExecutionContext['number']}") int number) {
		return (chunk) -> jdbc.batchUpdate("INSERT INTO TEST_ITEM (BATCH_NAME, PARTITION_NO, ITEM_NO) VALUES (?, ?, ?)",
				chunk.getItems().stream().map((item) -> new Object[] { batch, number, item }).toList());
	}

	@Bean
	Job partitionedTasklets(JobRepository jobRepository, Step taskletWorker) {
		return new JobBuilder("partitionedTasklets", jobRepository)
			.start(partitioned(jobRepository, "allTasklets", taskletWorker))
			.build();
	}

	@Bean
	Step taskletWorker(JobRepository jobRepository, PlatformTransactionManager transactionManager,
			Tasklet partitionTasklet) {
		return new StepBuilder("taskletWorker", jobRepository).tasklet(partitionTasklet, transactionManager).build();
	}

	@Bean
	@StepScope
	Tasklet partitionTasklet(@Value("#{jobParameters['total']}") long total,
			@Value("#{jobParameters['delayMs']}") long delayMs, @Value("#{stepExecutionContext['number']}") int number) {
		return (contribution, context) -> {
			Thread.sleep((number == 1) ? 0 : total * delayMs);
			return RepeatStatus.FINISHED;
		};
	}

}
