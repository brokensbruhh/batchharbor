package io.github.brokensbruhh.batchharbor.action;

/**
 * What an operator can do with a job execution.
 */
public enum ActionType {

	/** Ask the job to stop at the next chunk boundary. */
	STOP,

	/** Start a new execution that continues the failed or stopped one. */
	RESTART,

	/** Give up: the job instance can never be restarted. */
	ABANDON,

	/** Mark an execution of a dead node as failed, so that it can be restarted. */
	RECOVER

}
