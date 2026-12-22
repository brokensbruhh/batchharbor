package io.github.brokensbruhh.batchharbor.node;

import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Tracks active job executions on this JVM and notifies callers awaiting a restart launch.
 */
public class JobStarts {

	private final Map<Long, CompletableFuture<Long>> expected = new ConcurrentHashMap<>();

	private final Map<Long, Boolean> running = new ConcurrentHashMap<>();

	/** The future gets the id of the next execution of the job instance. */
	public CompletableFuture<Long> expect(long jobInstanceId) {
		CompletableFuture<Long> start = new CompletableFuture<>();
		this.expected.put(jobInstanceId, start);
		return start;
	}

	public void forget(long jobInstanceId, CompletableFuture<Long> start) {
		this.expected.remove(jobInstanceId, start);
	}

	/** Returns active execution IDs mapped to whether they were restarted by BatchHarbor. */
	public Map<Long, Boolean> running() {
		return Map.copyOf(this.running);
	}

	void started(long jobInstanceId, long jobExecutionId) {
		CompletableFuture<Long> start = this.expected.remove(jobInstanceId);
		this.running.put(jobExecutionId, start != null);
		if (start != null) {
			start.complete(jobExecutionId);
		}
	}

	void ended(long jobExecutionId) {
		this.running.remove(jobExecutionId);
	}

}
