package io.github.brokensbruhh.batchharbor.node;

import java.time.Duration;
import java.util.List;

import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import org.junit.jupiter.api.Test;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class FailureCauseTests {

	private final SecretMasker masker = new SecretMasker(List.of("iban"));

	@Test
	void hidesSensitiveParametersAndPatterns() {
		JobParameters parameters = new JobParametersBuilder().addString("apiToken", "tok-secret-99")
			.addString("customerIban", "KZ1234567890")
			.addString("batch", "daily")
			.toJobParameters();
		JobExecution execution = new JobExecution(1L, new JobInstance(1L, "job"), parameters);
		execution.setStatus(BatchStatus.FAILED);
		execution.addFailureException(new IllegalStateException(
				"Rejected tok-secret-99 for KZ1234567890 with password=hunter2 and Authorization: Bearer eyJhbGciOi.J9-x_y in daily"));

		String cause = FailureCause.of(execution, this.masker);

		assertThat(cause).isEqualTo(
				"IllegalStateException: Rejected ****** for ****** with password=****** and Authorization: Bearer ****** in daily");
		assertThat(cause).doesNotContain("tok-secret-99", "KZ1234567890", "hunter2", "eyJhbGciOi.J9-x_y");
	}

	@Test
	void hidesSecretsBeforeCuttingToMaxLength() {
		JobParameters parameters = new JobParametersBuilder().addString("apiToken", "tok-boundary-secret-value")
			.toJobParameters();
		JobExecution execution = new JobExecution(2L, new JobInstance(2L, "job"), parameters);
		execution.setStatus(BatchStatus.FAILED);
		String prefix = "x".repeat(FailureCause.MAX_LENGTH - "IllegalStateException: ".length() - SecretMasker.MASK.length());
		execution.addFailureException(new IllegalStateException(prefix + "tok-boundary-secret-value password=hunter2"));

		String cause = FailureCause.of(execution, this.masker);

		assertThat(cause).hasSize(FailureCause.MAX_LENGTH);
		assertThat(cause).doesNotContain("tok-boundary", "hunter2");
		assertThat(cause).endsWith(SecretMasker.MASK);
	}

	@Test
	void returnsNullWhenStoppedOrWithoutExceptions() {
		JobExecution stopped = new JobExecution(3L, new JobInstance(3L, "job"), new JobParameters());
		stopped.setStatus(BatchStatus.STOPPED);
		stopped.addFailureException(new IllegalStateException("password=hunter2"));
		assertThat(FailureCause.of(stopped, this.masker)).isNull();

		JobExecution failedWithoutExceptions = new JobExecution(4L, new JobInstance(4L, "job"), new JobParameters());
		failedWithoutExceptions.setStatus(BatchStatus.FAILED);
		assertThat(FailureCause.of(failedWithoutExceptions, this.masker)).isNull();
	}

	@Test
	void listenerHidesSecretsInFailureCause() {
		NodeRepository repository = mock(NodeRepository.class);
		NodeHeartbeat heartbeat = mock(NodeHeartbeat.class);
		JobStarts jobStarts = new JobStarts();
		NodeTrackingListener listener = new NodeTrackingListener(repository, heartbeat, jobStarts, this.masker);

		JobParameters parameters = new JobParametersBuilder().addString("apiToken", "tok-987654").toJobParameters();
		JobExecution execution = new JobExecution(5L, new JobInstance(5L, "job"), parameters);
		execution.setStatus(BatchStatus.FAILED);
		execution.addFailureException(
				new IllegalStateException("Failed tok-987654 password=hunter2 Bearer eyJhbGciOi.J9-x_y"));

		listener.afterJob(execution);

		verify(repository).markFinished(5L, "IllegalStateException: Failed ****** password=****** Bearer ******",
				Duration.ZERO);
	}

}
