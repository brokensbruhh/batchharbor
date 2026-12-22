package io.github.brokensbruhh.batchharbor.node;

/**
 * Liveness state of the JVM owning a job execution.
 */
public enum NodeLiveness {

	/** The node reported a heartbeat recently. */
	ALIVE,

	/** The node is known, but its heartbeat is overdue. */
	DEAD,

	/** Execution has no recorded owning node. */
	UNKNOWN

}
