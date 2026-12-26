package io.github.brokensbruhh.batchharbor.node;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import org.springframework.batch.core.job.JobExecution;

/**
 * Tracks active job executions on this JVM and notifies callers awaiting a restart launch.
 */
public class JobStarts {

	private final Map<Long, CompletableFuture<Long>> expected = new ConcurrentHashMap<>();

	private final Map<Long, RunningJob> running = new ConcurrentHashMap<>();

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
		return this.running.entrySet()
			.stream()
			.filter((it) -> !it.getValue().isEnded())
			.collect(Collectors.toUnmodifiableMap(Map.Entry::getKey, (it) -> it.getValue().restarted()));
	}

	void started(JobExecution jobExecution) {
		CompletableFuture<Long> start = this.expected.remove(jobExecution.getJobInstance().getId());
		this.running.put(jobExecution.getId(), new RunningJob(jobExecution, start != null));
		if (start != null) {
			start.complete(jobExecution.getId());
		}
	}

	void endSaved(long jobExecutionId) {
		RunningJob job = this.running.get(jobExecutionId);
		if (job != null) {
			job.endSaved();
		}
	}

	/** Nobody waits for the job any more, but its end still has to be recorded. */
	void ended(long jobExecutionId) {
		RunningJob job = this.running.get(jobExecutionId);
		if (job != null) {
			job.ended();
		}
	}

	void endRecorded(long jobExecutionId) {
		this.running.remove(jobExecutionId);
	}

	List<RunningJob> missedEnds(Duration patience) {
		return this.running.values().stream().filter((it) -> it.isOver(patience)).toList();
	}

}
