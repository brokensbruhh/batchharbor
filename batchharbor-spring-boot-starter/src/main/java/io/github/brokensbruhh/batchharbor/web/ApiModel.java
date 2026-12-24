package io.github.brokensbruhh.batchharbor.web;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonRawValue;
import io.github.brokensbruhh.batchharbor.action.ActionDecision;
import io.github.brokensbruhh.batchharbor.action.ActionRecord;
import io.github.brokensbruhh.batchharbor.action.ActionStatus;
import io.github.brokensbruhh.batchharbor.action.ActionType;
import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import io.github.brokensbruhh.batchharbor.query.ExecutionDetails;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import io.github.brokensbruhh.batchharbor.query.Page;
import org.jspecify.annotations.Nullable;

/**
 * JSON of the API. Separate from the query model, so that internal changes do not break the
 * user interface.
 */
final class ApiModel {

	private ApiModel() {
	}

	record Overview(Instant since, Map<ExecutionState, Long> counts) {
	}

	/**
	 * @param now time of the server, the console counts durations from it
	 * @param stale whether the server cannot read the database now
	 * @param dashboard {@link Dashboard} as JSON, null if it has not changed or is not known
	 */
	record Update(Instant now, boolean stale, @JsonRawValue @Nullable String dashboard) {
	}

	record Dashboard(Map<ExecutionState, Long> counts, List<Execution> jobs, ExecutionList recent,
			List<Execution> stuck) {

		static Dashboard of(io.github.brokensbruhh.batchharbor.query.Dashboard it) {
			return new Dashboard(it.counts(), executions(it.jobs()), ExecutionList.of(it.recent()),
					executions(it.stuck()));
		}

		private static List<Execution> executions(List<ExecutionSummary> executions) {
			return executions.stream().map(Execution::of).toList();
		}

	}

	record ExecutionList(List<Execution> items, @Nullable Long nextCursor) {

		static ExecutionList of(Page<ExecutionSummary> page) {
			return new ExecutionList(page.items().stream().map(Execution::of).toList(), page.nextCursor());
		}

	}

	record Execution(long id, long instanceId, String jobName, ExecutionState state, @Nullable Instant startedAt,
			@Nullable Instant endedAt, @Nullable Long durationMs, @Nullable Node node) {

		static Execution of(ExecutionSummary it) {
			ExecutionSummary.Node source = it.node();
			Node node = (source != null) ? new Node(source.hostName(), source.lastHeartbeatAt()) : null;
			return new Execution(it.id(), it.instanceId(), it.jobName(), it.state(), it.startedAt(), it.endedAt(),
					millis(it.duration()), node);
		}

	}

	record Node(String hostName, Instant lastHeartbeatAt) {
	}

	/**
	 * @param failureCause root cause, null if it is not known
	 * @param exitMessage beginning of the stack trace, often without the root cause
	 * @param doneEarlier steps completed by an earlier execution and not repeated by this one
	 * @param attempts the newest executions of the same job instance, newest first
	 * @param attempt which attempt this execution is, starting from 1
	 * @param attemptCount how many attempts there are, may be more than in the list
	 * @param allowedActions every action, with the reason if it is not possible
	 */
	record Details(Execution execution, @Nullable String exitCode, @Nullable String failureCause,
			@Nullable String exitMessage, List<Parameter> parameters, List<Step> steps,
			List<ExecutionDetails.DoneStep> doneEarlier, List<Execution> attempts, long attempt, long attemptCount,
			List<ActionDecision> allowedActions) {

		static Details of(ExecutionDetails it, SecretMasker masker, List<ActionDecision> allowedActions) {
			List<String> secrets = it.parameters()
				.stream()
				.filter((parameter) -> masker.isSensitive(parameter.name()) && parameter.value() != null)
				.map(ExecutionDetails.Parameter::value)
				.toList();
			return new Details(Execution.of(it.summary()), it.exitCode(), masker.maskText(it.failureCause(), secrets),
					masker.maskText(it.exitMessage(), secrets),
					it.parameters().stream().map((parameter) -> Parameter.of(parameter, masker, secrets)).toList(),
					it.steps().stream().map((step) -> Step.of(step, masker, secrets)).toList(), it.doneEarlier(),
					it.attempts().stream().map(Execution::of).toList(), it.attempt(), it.attemptCount(), allowedActions);
		}

	}

	record Parameter(String name, String type, @Nullable String value, boolean identifying, boolean masked) {

		static Parameter of(ExecutionDetails.Parameter it, SecretMasker masker, List<String> secrets) {
			String value = (it.value() != null && masker.isSensitive(it.name())) ? SecretMasker.MASK
					: masker.maskText(it.value(), secrets);
			boolean masked = value != null && !value.equals(it.value());
			return new Parameter(it.name(), it.type(), value, it.identifying(), masked);
		}

	}

	record Step(long id, String name, String status, @Nullable Instant startedAt, @Nullable Instant endedAt,
			@Nullable Long durationMs, long read, long written, long filtered, long skipped, long commits,
			long rollbacks, @Nullable String exitMessage) {

		static Step of(ExecutionDetails.Step it, SecretMasker masker, List<String> secrets) {
			return new Step(it.id(), it.name(), it.status(), it.startedAt(), it.endedAt(), millis(it.duration()),
					it.readCount(), it.writeCount(), it.filterCount(), it.skipCount(), it.commitCount(),
					it.rollbackCount(), masker.maskText(it.exitMessage(), secrets));
		}

	}

	/**
	 * @param denial why the user cannot do anything, null if they can
	 */
	record Session(@Nullable String user, boolean canAct, @Nullable String denial, @Nullable Csrf csrf) {
	}

	record Csrf(String headerName, String token) {
	}

	/**
	 * @param confirmation name of the job, if the action needs a confirmation
	 */
	record ActionBody(@Nullable ActionType type, @Nullable String reason, @Nullable String confirmation) {
	}

	/**
	 * @param jobNames names of the jobs by execution id, without deleted executions
	 */
	record ActionList(List<Action> items, Map<Long, String> jobNames, @Nullable Long nextCursor) {
	}

	record Action(String key, long executionId, ActionType type, ActionStatus status, String user,
			@Nullable String reason, @Nullable String warning, @Nullable String message, @Nullable Long newExecutionId,
			Instant requestedAt, @Nullable Instant finishedAt) {

		static Action of(ActionRecord it) {
			return new Action(it.key(), it.executionId(), it.type(), it.status(), it.user(), it.reason(), it.warning(),
					it.message(), it.newExecutionId(), it.requestedAt(), it.finishedAt());
		}

	}

	/**
	 * Problem Details, RFC 9457.
	 * @param code tells the user interface what to do, null if there is nothing special
	 */
	record Problem(String type, String title, int status, String detail, @Nullable String code) {
	}

	private static @Nullable Long millis(@Nullable Duration duration) {
		return (duration != null) ? duration.toMillis() : null;
	}

}
