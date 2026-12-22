package io.github.brokensbruhh.batchharbor.action;

import java.time.LocalDateTime;
import java.util.List;

import org.junit.jupiter.api.Test;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.SimpleJob;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.AbstractStep;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.tasklet.StoppableTasklet;
import org.springframework.batch.core.step.tasklet.Tasklet;
import org.springframework.batch.core.step.tasklet.TaskletStep;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class StopRequestTests {

	private final JobRepository repository = mock(JobRepository.class);

	private final JobExecution execution = new JobExecution(1, new JobInstance(2, "job"), new JobParameters());

	private final SimpleJob job = new SimpleJob("job");

	@Test
	void keepsOnlyRunningStepsThatHaveSomethingToStop() {
		this.job.setSteps(List.of(tasklet("ordinary", mock(Tasklet.class)),
				tasklet("process", mock(StoppableTasklet.class)), tasklet("finished", mock(StoppableTasklet.class)),
				new OwnStep()));
		running("ordinary");
		running("process");
		running("finished").setStatus(BatchStatus.COMPLETED);
		running("own");
		running("ordinary:partition0");

		assertThat(StopRequest.of(this.execution, (name) -> this.job).getStepExecutions())
			.extracting(StepExecution::getStepName)
			.containsExactlyInAnyOrder("process", "own");
		assertThat(StopRequest.of(this.execution, (name) -> null).getStepExecutions()).isEmpty();
	}

	/** Spring Batch writes all of this back. */
	@Test
	void keepsWhatTheDatabaseKnowsAboutTheExecution() {
		this.execution.setVersion(3);
		this.execution.setStatus(BatchStatus.STARTED);
		this.execution.setStartTime(LocalDateTime.of(2026, 12, 22, 10, 0));
		this.execution.setCreateTime(LocalDateTime.of(2026, 12, 22, 9, 59));
		this.execution.getExecutionContext().putString("file", "a.csv");

		assertThat(StopRequest.of(this.execution, (name) -> this.job)).usingRecursiveComparison()
			.isEqualTo(this.execution);
	}

	private StepExecution running(String step) {
		StepExecution stepExecution = new StepExecution(10 + this.execution.getStepExecutions().size(), step,
				this.execution);
		stepExecution.setStatus(BatchStatus.STARTED);
		this.execution.addStepExecution(stepExecution);
		return stepExecution;
	}

	private TaskletStep tasklet(String name, Tasklet tasklet) {
		TaskletStep step = new TaskletStep(this.repository);
		step.setName(name);
		step.setTasklet(tasklet);
		return step;
	}

	private class OwnStep extends AbstractStep {

		OwnStep() {
			super(StopRequestTests.this.repository);
			setName("own");
		}

		@Override
		protected void doExecute(StepExecution stepExecution) {
		}

		@Override
		public void stop(StepExecution stepExecution) {
			// For example, cancels a request to another system.
		}

	}

}
