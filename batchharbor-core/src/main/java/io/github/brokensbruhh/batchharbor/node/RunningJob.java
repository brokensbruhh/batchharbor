package io.github.brokensbruhh.batchharbor.node;

import java.time.Duration;

import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.job.JobExecution;

/**
 * A job of this JVM until its end is recorded.
 */
final class RunningJob {

	private final JobExecution execution;

	private final boolean restarted;

	private volatile @Nullable Integer savedVersion;

	private volatile boolean ended;

	private @Nullable Long endSeenAt;

	/**
	 * @param restarted whether BatchHarbor restarted it
	 */
	RunningJob(JobExecution execution, boolean restarted) {
		this.execution = execution;
		this.restarted = restarted;
	}

	JobExecution execution() {
		return this.execution;
	}

	boolean restarted() {
		return this.restarted;
	}

	/** Spring Batch has saved the end and calls the listeners. */
	void endSaved() {
		this.savedVersion = this.execution.getVersion();
	}

	boolean isEndSaved() {
		return this.savedVersion != null;
	}

	void ended() {
		this.ended = true;
	}

	boolean isEnded() {
		return this.ended;
	}

	/**
	 * Whether the job is over, but this is not recorded. Called by one thread.
	 * @param patience how long Spring Batch may wait for the database to save the end
	 */
	boolean isOver(Duration patience) {
		if (this.ended) {
			return true;
		}
		if (this.execution.getEndTime() == null) {
			return false;
		}
		Integer saved = this.savedVersion;
		if (saved != null) {
			// Listeners may work for hours. If one of them fails, the rest are not called, and
			// Spring Batch saves the execution once more.
			return !saved.equals(this.execution.getVersion());
		}
		long now = System.nanoTime();
		if (this.endSeenAt == null) {
			this.endSeenAt = now;
		}
		return now - this.endSeenAt >= patience.toNanos();
	}

}
