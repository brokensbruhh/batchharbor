package io.github.brokensbruhh.batchharbor.action;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.stream.LongStream;
import java.util.stream.Stream;

import io.github.brokensbruhh.batchharbor.node.JobStarts;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeLiveness;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionDetails;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.partition.PartitionStep;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.ListableStepLocator;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.tasklet.TaskletStep;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.withSettings;

/**
 * Reading one step from Spring Batch takes several queries, so a stopped job with many
 * partitions must not read them all.
 */
class InterruptedTaskletsTests {

	private static final String TASKLET = TaskletStep.class.getName();

	private final JobRepository jobRepository = mock(JobRepository.class);

	private final Job job = mock(Job.class, withSettings().extraInterfaces(ListableStepLocator.class));

	private ActionService service;

	@BeforeEach
	void stoppedJob() {
		NodeRepository nodes = mock(NodeRepository.class);
		given(nodes.liveness(anyLong(), any())).willReturn(NodeLiveness.ALIVE);
		given(nodes.isFinished(1)).willReturn(true);
		given(this.job.isRestartable()).willReturn(true);
		this.service = new ActionService(this.jobRepository, mock(JobOperator.class), (name) -> this.job,
				mock(ExecutionQueryRepository.class), nodes, mock(AuditRepository.class), new JobStarts(),
				new NodeHeartbeat(nodes, Duration.ofSeconds(10), Duration.ofSeconds(60)), 1);
	}

	@Test
	void readsOnePartitionOfEveryUnfinishedStep() {
		saved(1000, TASKLET);
		Stream<ExecutionDetails.Step> partitions = LongStream.range(1000, 2000)
			.mapToObj((id) -> step(id, "callBank:p" + id, "STOPPED"));

		assertThat(restartWarning(partitions.toList())).contains("callBank (1000 partitions).");

		verify(this.jobRepository).getStepExecution(1000);
		verify(this.jobRepository, never()).getStepExecution(1001);
		verify(this.jobRepository, never()).getJobExecution(anyLong());
	}

	@Test
	void looksFurtherIfAPartitionDidNotSaveItsType() {
		saved(1, null);
		saved(2, TASKLET);

		assertThat(restartWarning(List.of(step(1, "callBank:p1", "STOPPED"), step(2, "callBank:p2", "STOPPED"))))
			.contains("callBank (2 partitions).");
	}

	@Test
	void givesUpIfNoPartitionHasAType() {
		Stream<ExecutionDetails.Step> partitions = LongStream.range(0, 5000)
			.mapToObj((id) -> step(id, "callBank:p" + id, "STOPPED"));

		assertThat(restartWarning(partitions.toList())).isNull();

		verify(this.jobRepository, times(100)).getStepExecution(anyLong());
	}

	@Test
	void partitionedStepMayHaveTheSameNameAsItsPartitions() {
		saved(1, PartitionStep.class.getName());
		saved(2, TASKLET);

		assertThat(restartWarning(List.of(step(1, "callBank", "STOPPED"), step(2, "callBank:p1", "STOPPED"))))
			.contains("callBank (1 partition).");
	}

	@Test
	void stepsWithAColonInTheNameAreNotPartitions() {
		given(((ListableStepLocator) this.job).getStepNames()).willReturn(List.of("bank:load", "bank:call"));
		saved(1, "org.springframework.batch.core.step.item.ChunkOrientedStep");
		saved(2, TASKLET);

		assertThat(restartWarning(List.of(step(1, "bank:load", "STOPPED"), step(2, "bank:call", "STOPPED"))))
			.contains("bank:call.");
	}

	/** A flow that goes on after a failed step marks that step as abandoned, and it never runs again. */
	@Test
	void readsNothingIfNoStepRunsAgain() {
		assertThat(restartWarning(List.of(step(1, "load", "COMPLETED"), step(2, "callBank", "ABANDONED")))).isNull();

		verifyNoInteractions(this.jobRepository);
	}

	/** Recover marks a running step as failed, but its exit code stays as it was at the start. */
	@Test
	void asksForConfirmationAfterRecover() {
		saved(1, TASKLET);

		ActionDecision restart = restart(BatchStatus.FAILED, List.of(step(1, "callBank", "FAILED", "EXECUTING")));

		assertThat(restart.warning()).contains("callBank.");
	}

	@Test
	void onlyNamesTheStepAfterAnOrdinaryFailure() {
		saved(1, TASKLET);

		ActionDecision restart = restart(BatchStatus.FAILED, List.of(step(1, "callBank", "FAILED")));

		assertThat(restart.warning()).isNull();
		assertThat(restart.note()).contains("callBank.");
	}

	/** An open page of the job asks for this again and again. */
	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void explainsInOneLineWhyTheStepsCannotBeRead(CapturedOutput output) {
		given(this.jobRepository.getStepExecution(1)).willThrow(new IllegalArgumentException(
				"Unable to deserialize the execution context", new ClassNotFoundException("com.acme.Position")));

		assertThat(restartWarning(List.of(step(1, "callBank", "STOPPED")))).contains("could not read its steps");

		assertThat(output).contains("ClassNotFoundException: com.acme.Position").doesNotContain("\tat ");
	}

	private @Nullable String restartWarning(List<ExecutionDetails.Step> steps) {
		return restart(BatchStatus.STOPPED, steps).warning();
	}

	private ActionDecision restart(BatchStatus status, List<ExecutionDetails.Step> steps) {
		ExecutionSummary summary = new ExecutionSummary(1, 1, "job", ExecutionState.valueOf(status.name()),
				Instant.EPOCH, Instant.EPOCH, null, null);
		ExecutionDetails execution = new ExecutionDetails(summary, status, null, null, null, List.of(), steps,
				List.of(), List.of(summary), 1, 1);
		return this.service.decisions(execution)
			.stream()
			.filter((it) -> it.type() == ActionType.RESTART)
			.findFirst()
			.orElseThrow();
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
		return step(id, name, status, status);
	}

	private static ExecutionDetails.Step step(long id, String name, String status, String exitCode) {
		return new ExecutionDetails.Step(id, name, status, exitCode, Instant.EPOCH, Instant.EPOCH, null, 0, 0, 0, 0, 0,
				0, null);
	}

}
