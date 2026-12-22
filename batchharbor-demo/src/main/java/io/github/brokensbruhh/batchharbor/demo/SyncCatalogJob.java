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
import org.springframework.batch.infrastructure.repeat.RepeatStatus;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.task.SimpleAsyncTaskExecutor;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Eight parallel partitions, one per supplier. One supplier is always down.
 */
@Configuration
class SyncCatalogJob {

	private static final int SUPPLIERS = 8;

	private static final int BROKEN_SUPPLIER = 5;

	@Bean
	Job syncCatalog(JobRepository jobRepository, Step syncSuppliers) {
		return new JobBuilder("syncCatalog", jobRepository).start(syncSuppliers).build();
	}

	@Bean
	Step syncSuppliers(JobRepository jobRepository, Step syncSupplier) {
		return new StepBuilder("syncSuppliers", jobRepository)
			.partitioner("syncSupplier", (gridSize) -> suppliers())
			.step(syncSupplier)
			.gridSize(SUPPLIERS)
			.taskExecutor(new SimpleAsyncTaskExecutor("supplier-"))
			.build();
	}

	private static Map<String, ExecutionContext> suppliers() {
		Map<String, ExecutionContext> partitions = new HashMap<>();
		for (int supplier = 1; supplier <= SUPPLIERS; supplier++) {
			ExecutionContext context = new ExecutionContext();
			context.putInt("supplier", supplier);
			partitions.put("supplier-" + supplier, context);
		}
		return partitions;
	}

	@Bean
	Step syncSupplier(JobRepository jobRepository, PlatformTransactionManager transactionManager,
			Tasklet supplierTasklet) {
		return new StepBuilder("syncSupplier", jobRepository).tasklet(supplierTasklet, transactionManager).build();
	}

	@Bean
	@StepScope
	Tasklet supplierTasklet(@Value("#{stepExecutionContext['supplier']}") int supplier) {
		return (contribution, context) -> {
			if (supplier == BROKEN_SUPPLIER) {
				throw new IllegalStateException("Supplier " + supplier + " answered 503 Service Unavailable");
			}
			return RepeatStatus.FINISHED;
		};
	}

}
