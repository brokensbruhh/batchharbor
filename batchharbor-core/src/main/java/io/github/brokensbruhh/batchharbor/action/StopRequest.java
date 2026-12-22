package io.github.brokensbruhh.batchharbor.action;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.step.Step;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.StepLocator;
import org.springframework.batch.core.step.StoppableStep;
import org.springframework.batch.core.step.tasklet.StoppableTasklet;
import org.springframework.batch.core.step.tasklet.TaskletStep;

/**
 * What is given to {@code JobOperator.stop}. A running step sees that its job is stopped when it
 * saves the next chunk. But if this application knows the job, Spring Batch also writes to the row
 * of the step. When the step saves its progress at that moment, one of the two fails: the job ends
 * as FAILED instead of STOPPED, or the user gets an error although the job stops. So the steps are
 * left out, except those that really have something to stop.
 */
final class StopRequest {

	private StopRequest() {
	}

	static JobExecution of(JobExecution execution, JobLookup jobs) {
		JobExecution request = new JobExecution(execution.getId(), execution.getJobInstance(),
				execution.getJobParameters());
		request.setVersion(execution.getVersion());
		request.setStatus(execution.getStatus());
		request.setExitStatus(execution.getExitStatus());
		request.setCreateTime(execution.getCreateTime());
		request.setStartTime(execution.getStartTime());
		request.setExecutionContext(execution.getExecutionContext());
		Job job = jobs.find(execution.getJobInstance().getJobName());
		if (job instanceof StepLocator steps) {
			execution.getStepExecutions()
				.stream()
				.filter((it) -> it.getStatus().isRunning() && hasSomethingToStop(steps, it))
				.forEach(request::addStepExecution);
		}
		return request;
	}

	private static boolean hasSomethingToStop(StepLocator steps, StepExecution execution) {
		Step step = steps.getStep(execution.getStepName());
		if (step instanceof TaskletStep tasklet && tasklet.getTasklet() instanceof StoppableTasklet) {
			return true;
		}
		return step instanceof StoppableStep && overridesStop(step);
	}

	/** The default method only marks the copy of the step execution that it gets. */
	private static boolean overridesStop(Step step) {
		try {
			return step.getClass().getMethod("stop", StepExecution.class).getDeclaringClass() != StoppableStep.class;
		}
		catch (NoSuchMethodException ex) {
			return false;
		}
	}

}
