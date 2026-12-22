package io.github.brokensbruhh.batchharbor.action;

/**
 * State of an action in the journal.
 */
public enum ActionStatus {

	IN_PROGRESS, SUCCEEDED,

	/** Not allowed; nothing was changed. */
	REJECTED,

	/** Something went wrong, details are in the application log. */
	FAILED

}
