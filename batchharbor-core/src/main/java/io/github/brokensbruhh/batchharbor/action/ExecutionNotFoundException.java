package io.github.brokensbruhh.batchharbor.action;

/**
 * There is no such job execution.
 */
public class ExecutionNotFoundException extends ActionRejectedException {

	public ExecutionNotFoundException(long executionId) {
		super("Job execution " + executionId + " does not exist");
	}

}
