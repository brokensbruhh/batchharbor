package io.github.brokensbruhh.batchharbor.action;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import io.github.brokensbruhh.batchharbor.node.JobStarts;
import io.github.brokensbruhh.batchharbor.node.NodeLiveness;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionDetails;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.tasklet.TaskletStep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Reading one step from Spring Batch takes several queries, so a stopped job with many
 * partitions must not read them all.
 */
class InterruptedTaskletsTests {

	private static final String TASKLET = TaskletStep.class.getName();

	private final JobRepository jobRepository = mock(JobRepository.class);

	private ActionService service;

	@BeforeEach
	void stoppedJob() {
		NodeRepository nodes = mock(NodeRepository.class);
		given(nodes.liveness(anyLong(), any())).willReturn(NodeLiveness.ALIVE);
		given(nodes.isFinished(1)).willReturn(true);
		Job job = mock(Job.class);
		given(job.isRestartable()).willReturn(true);
		this.service = new ActionService(this.jobRepository, mock(JobOperator.class), (name) -> job,
				mock(ExecutionQueryRepository.class), nodes, mock(AuditRepository.class), new JobStarts(), "node",
				Duration.ofSeconds(60), 1);
	}

	@Test
	void readsOnePartitionOfEveryUnfinishedStep() {
		saved(1000, TASKLET);
		Stream<ExecutionDetails.Step> partitions = LongStream.range(1000, 2000)
			.mapToObj((id) -> step(id, "callBank:p" + id, "STOPPED"));

		assertThat(restartWarning(partitions.toList())).contains("callBank.");

		verify(this.jobRepository).getStepExecution(1000);
		verify(this.jobRepository, never()).getStepExecution(1001);
		verify(this.jobRepository, never()).getJobExecution(anyLong());
	}

	@Test
	void looksFurtherIfAPartitionDidNotSaveItsType() {
		saved(1, null);
		saved(2, TASKLET);

		assertThat(restartWarning(List.of(step(1, "callBank:p1", "STOPPED"), step(2, "callBank:p2", "STOPPED"))))
			.contains("callBank.");
	}

	@Test
	void readsNothingIfAllStepsAreCompleted() {
		assertThat(restartWarning(List.of(step(1, "load", "COMPLETED")))).isNull();

		verifyNoInteractions(this.jobRepository);
	}

	private @Nullable String restartWarning(List<ExecutionDetails.Step> steps) {
		ExecutionSummary summary = new ExecutionSummary(1, 1, "job", ExecutionState.STOPPED, Instant.EPOCH,
				Instant.EPOCH, null, null);
		ExecutionDetails execution = new ExecutionDetails(summary, BatchStatus.STOPPED, null, null, null, List.of(),
				steps, List.of(), List.of(summary), 1, 1);
		return this.service.decisions(execution)
			.stream()
			.filter((it) -> it.type() == ActionType.RESTART)
			.findFirst()
			.orElseThrow()
			.warning();
	}

	private void saved(long id, @Nullable String type) {
		StepExecution step = new StepExecution(id, "callBank",
				new JobExecution(1, new JobInstance(1, "job"), new JobParameters()));
		if (type != null) {
			step.getExecutionContext().putString("batch.stepType", type);
		}
		given(this.jobRepository.getStepExecution(id)).willReturn(step);
	}

	private static ExecutionDetails.Step step(long id, String name, String status) {
		return new ExecutionDetails.Step(id, name, status, Instant.EPOCH, Instant.EPOCH, null, 0, 0, 0, 0, 0, 0, null);
	}

}
