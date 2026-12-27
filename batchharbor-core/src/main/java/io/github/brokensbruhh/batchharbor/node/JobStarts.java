package io.github.brokensbruhh.batchharbor.node;

import java.util.Collection;
import java.util.Collections;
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

	void started(JobExecution jobExecution, boolean nodeRecorded) {
		CompletableFuture<Long> start = this.expected.remove(jobExecution.getJobInstance().getId());
		this.running.put(jobExecution.getId(), new RunningJob(jobExecution, start != null, nodeRecorded));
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

	/** Spring Batch skips beforeJob, but not afterJob, if it could not save the start of the job. */
	RunningJob find(JobExecution jobExecution) {
		RunningJob job = this.running.get(jobExecution.getId());
		if (job == null) {
			job = new RunningJob(jobExecution, false, false);
			job.endSaved();
		}
		return job;
	}

	/** Nobody waits for the job any more, but its end still has to be recorded. */
	void ended(RunningJob job) {
		job.ended();
		this.running.put(job.id(), job);
	}

	void remove(RunningJob job) {
		this.running.remove(job.id(), job);
	}

	Collection<RunningJob> all() {
		return Collections.unmodifiableCollection(this.running.values());
	}

}
