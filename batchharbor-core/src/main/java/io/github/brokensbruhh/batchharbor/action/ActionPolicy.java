package io.github.brokensbruhh.batchharbor.action;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import io.github.brokensbruhh.batchharbor.node.NodeLiveness;
import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.BatchStatus;

/**
 * The only place that decides which actions are possible. The user interface just shows the
 * result.
 */
final class ActionPolicy {

	private ActionPolicy() {
	}

	/**
	 * @param status status from the Spring Batch tables
	 * @param recovered whether a step was still running when the execution was recovered. It may have
	 * done a part of its work
	 * @param liveness state of the node that runs or ran the execution
	 * @param finished whether that node reported that it finished the execution
	 * @param stepRunning whether a step is still marked as running. A stop marks only the execution,
	 * the step does the rest itself, unless its node dies before that
	 * @param latestAttempt whether the job instance has no newer execution
	 * @param jobPresence whether this application is able to run the job
	 * @param interruptedTasklets finds the steps that have no saved position and start from scratch,
	 * gives null if it could not. Slow, so it is asked only when the answer matters
	 * @param savedAfterDeath tells whether a step was saved after the last heartbeat of the node, as
	 * remote workers do. Asked only when the node is dead
	 */
	record Facts(BatchStatus status, boolean recovered, NodeLiveness liveness, boolean finished,
			boolean stepRunning, boolean latestAttempt, JobPresence jobPresence,
			Supplier<@Nullable List<String>> interruptedTasklets, BooleanSupplier savedAfterDeath) {

		/** The node is alive and has not reported the end, so it may still be working. */
		boolean mayStillRun() {
			return !this.finished && this.liveness == NodeLiveness.ALIVE;
		}

		/** Spring Batch does not restart such an execution until it is recovered. */
		boolean endedWithARunningStep() {
			return this.stepRunning && this.latestAttempt
					&& (this.status == BatchStatus.STOPPED || this.status == BatchStatus.FAILED);
		}

	}

	enum JobPresence {

		RESTARTABLE, NOT_RESTARTABLE, UNKNOWN_JOB

	}

	static ActionDecision decide(ActionType type, Facts facts) {
		return switch (type) {
			case STOP -> stop(facts);
			case RESTART -> restart(facts);
			case ABANDON -> abandon(facts);
			case RECOVER -> recover(facts);
		};
	}

	private static ActionDecision stop(Facts facts) {
		return switch (facts.status()) {
			case STARTING, STARTED -> {
				if (facts.liveness() == NodeLiveness.DEAD) {
					yield ActionDecision.deny(ActionType.STOP, "Its node is dead, so there is nothing to stop. Recover it");
				}
				yield facts.finished()
						? ActionDecision.deny(ActionType.STOP, "It has ended, but Spring Batch could not save that. Recover it")
						: ActionDecision.allow(ActionType.STOP);
			}
			case STOPPING -> ActionDecision.deny(ActionType.STOP, "It is already stopping");
			default -> ActionDecision.deny(ActionType.STOP, "It is not running");
		};
	}

	private static ActionDecision restart(Facts facts) {
		String obstacle = switch (facts.status()) {
			case STARTING, STARTED, STOPPING -> (facts.liveness() == NodeLiveness.DEAD)
					? "Its node is dead. Recover it first"
					: facts.finished() ? "It has ended, but Spring Batch could not save that. Recover it first"
							: "It is still running";
			case COMPLETED -> "It is completed";
			case ABANDONED -> "It is abandoned";
			case UNKNOWN -> "Spring Batch does not restart executions with status UNKNOWN: "
					+ "it is not known what was saved. Check the data by hand";
			case FAILED, STOPPED -> null;
		};
		if (obstacle == null && !facts.latestAttempt()) {
			obstacle = "It has already been restarted";
		}
		if (obstacle == null && facts.jobPresence() == JobPresence.UNKNOWN_JOB) {
			obstacle = "This application does not have the job";
		}
		if (obstacle == null && facts.jobPresence() == JobPresence.NOT_RESTARTABLE) {
			obstacle = "The job is declared as not restartable";
		}
		if (obstacle == null && facts.endedWithARunningStep()) {
			obstacle = switch (facts.liveness()) {
				case DEAD -> "Its node died before the last step ended. Recover it first";
				case ALIVE -> facts.finished()
						? "Its last step has ended, but Spring Batch could not save that. Recover it first"
						: "Its last step has not ended yet";
				case UNKNOWN -> "It is not known whether its last step has ended. Recover it first";
			};
		}
		if (obstacle != null) {
			return ActionDecision.deny(ActionType.RESTART, obstacle);
		}
		List<String> warnings = new ArrayList<>();
		if (facts.mayStillRun()) {
			warnings.add("Its node is alive and has not reported the end of the work. "
					+ "If it is still working, the same data will be processed twice.");
		}
		if (facts.status() == BatchStatus.STOPPED && !facts.finished() && facts.liveness() == NodeLiveness.UNKNOWN) {
			warnings.add("It is not known whether the job has really stopped. "
					+ "If it is still working, the same data will be processed twice.");
		}
		String repeatedWork = repeatedWork(facts.interruptedTasklets().get());
		// The transaction of the step is rolled back after an error. A name to type on every restart
		// would only teach people not to read the warnings.
		boolean ordinaryFailure = facts.status() == BatchStatus.FAILED && !facts.recovered();
		if (repeatedWork != null && !ordinaryFailure) {
			warnings.add(repeatedWork);
		}
		return new ActionDecision(ActionType.RESTART, true, null,
				warnings.isEmpty() ? null : String.join(" ", warnings), ordinaryFailure ? repeatedWork : null);
	}

	private static @Nullable String repeatedWork(@Nullable List<String> tasklets) {
		if (tasklets == null) {
			return "BatchHarbor could not read its steps, see the application log. "
					+ "A step that has no saved position will repeat all its work.";
		}
		return tasklets.isEmpty() ? null
				: "These steps have no saved position and will repeat all their work, including what is already done: "
						+ String.join(", ", tasklets) + ".";
	}

	private static ActionDecision abandon(Facts facts) {
		if (facts.status() != BatchStatus.FAILED && facts.status() != BatchStatus.STOPPED) {
			return ActionDecision.deny(ActionType.ABANDON, "Only failed and stopped executions can be abandoned");
		}
		if (!facts.latestAttempt()) {
			return ActionDecision.deny(ActionType.ABANDON, "It has already been restarted");
		}
		return ActionDecision.confirm(ActionType.ABANDON,
				(facts.mayStillRun() ? "Its node is alive and has not reported the end of the work. " : "")
						+ "The job will never run again with the same parameters.");
	}

	private static ActionDecision recover(Facts facts) {
		if (!facts.status().isRunning() && !facts.endedWithARunningStep()) {
			return ActionDecision.deny(ActionType.RECOVER, "It is not running");
		}
		return switch (facts.liveness()) {
			case DEAD -> facts.savedAfterDeath().getAsBoolean()
					? ActionDecision.confirm(ActionType.RECOVER, "Its node is dead, but its steps were saved after that. "
							+ "If a remote worker is still busy, it will break and may process the same data twice.")
					: ActionDecision.allow(ActionType.RECOVER);
			// The node reports the end only when nothing runs any more.
			case ALIVE -> facts.finished() ? ActionDecision.allow(ActionType.RECOVER)
					: ActionDecision.deny(ActionType.RECOVER, "Its node is alive");
			case UNKNOWN -> ActionDecision.confirm(ActionType.RECOVER, "It is not known which node runs it. "
					+ "If the job is alive, it will break and may process the same data twice.");
		};
	}

}
