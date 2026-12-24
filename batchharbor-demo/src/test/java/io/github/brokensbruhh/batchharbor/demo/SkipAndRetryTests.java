package io.github.brokensbruhh.batchharbor.demo;

import java.io.IOException;
import java.util.Set;
import java.util.UUID;

import io.github.brokensbruhh.batchharbor.query.ExecutionDetails;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * What the console tells about a job that skips bad records and tries again after an error.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE)
class SkipAndRetryTests {

	private static EmbeddedPostgres postgres;

	@Autowired
	private JobOperator jobOperator;

	@Autowired
	private Job unreliable;

	@Autowired
	private ExecutionQueryRepository queries;

	@DynamicPropertySource
	static void dataSource(DynamicPropertyRegistry registry) throws IOException {
		postgres = EmbeddedPostgres.start();
		registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
		registry.add("spring.datasource.username", () -> "postgres");
		registry.add("spring.datasource.password", () -> "postgres");
	}

	@AfterAll
	static void stopPostgres() throws IOException {
		postgres.close();
	}

	@AfterEach
	void reset() {
		UnreliableJob.reset();
	}

	@Test
	void countsPaymentsSkippedByTheProcessorAndByTheWriter() throws Exception {
		UnreliableJob.withoutIban = Set.of(2L);
		UnreliableJob.refused = Set.of(8L);

		ExecutionDetails run = run();

		assertThat(run.summary().state()).isEqualTo(ExecutionState.COMPLETED);
		assertThat(run.failureCause()).isNull();
		ExecutionDetails.Step step = run.steps().get(0);
		assertThat(step.readCount()).isEqualTo(UnreliableJob.PAYMENTS);
		assertThat(step.skipCount()).isEqualTo(2);
		assertThat(step.writeCount()).isEqualTo(UnreliableJob.PAYMENTS - 2);
	}

	@Test
	void aRetryThatHelpsIsNotASkip() throws Exception {
		UnreliableJob.silence.put(3L, 2);

		ExecutionDetails run = run();

		assertThat(run.summary().state()).isEqualTo(ExecutionState.COMPLETED);
		ExecutionDetails.Step step = run.steps().get(0);
		assertThat(step.skipCount()).isZero();
		assertThat(step.writeCount()).isEqualTo(UnreliableJob.PAYMENTS);
	}

	@Test
	void tellsWhichPaymentWasOneTooMany() throws Exception {
		UnreliableJob.withoutIban = Set.of(1L, 2L, 3L);

		ExecutionDetails run = run();

		assertThat(run.summary().state()).isEqualTo(ExecutionState.FAILED);
		assertThat(run.failureCause()).isEqualTo("IllegalArgumentException: Payment 3 has no IBAN");
	}

	@Test
	void tellsWhyRetriesDidNotHelp() throws Exception {
		UnreliableJob.silence.put(3L, 100);

		ExecutionDetails run = run();

		assertThat(run.summary().state()).isEqualTo(ExecutionState.FAILED);
		assertThat(run.failureCause()).isEqualTo("IllegalStateException: The bank did not answer for payment 3");
	}

	private ExecutionDetails run() throws Exception {
		JobExecution execution = this.jobOperator.start(this.unreliable,
				new JobParametersBuilder().addString("id", UUID.randomUUID().toString()).toJobParameters());
		return this.queries.findExecution(execution.getId()).orElseThrow();
	}

}
