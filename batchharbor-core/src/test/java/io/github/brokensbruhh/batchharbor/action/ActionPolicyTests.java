package io.github.brokensbruhh.batchharbor.action;

import java.util.List;

import io.github.brokensbruhh.batchharbor.action.ActionPolicy.Facts;
import io.github.brokensbruhh.batchharbor.action.ActionPolicy.JobPresence;
import io.github.brokensbruhh.batchharbor.node.NodeLiveness;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;

import org.springframework.batch.core.BatchStatus;

import static org.assertj.core.api.Assertions.assertThat;

class ActionPolicyTests {

	private static Facts facts(BatchStatus status, NodeLiveness liveness, boolean finished) {
		return new Facts(status, liveness, finished, false, true, JobPresence.RESTARTABLE, List::of, () -> false);
	}

	private static String outcome(ActionType type, Facts facts) {
		ActionDecision decision = ActionPolicy.decide(type, facts);
		assertThat(decision.allowed()).isEqualTo(decision.reason() == null);
		if (!decision.allowed()) {
			assertThat(decision.warning()).isNull();
			return "deny";
		}
		return (decision.warning() != null) ? "confirm" : "allow";
	}

	/** The whole table of rules for an ordinary job. */
	@ParameterizedTest
	@CsvSource(textBlock = """
			# status,  node,    finished, STOP,  RESTART, ABANDON, RECOVER
			STARTING,  ALIVE,   false,    allow, deny,    deny,    deny
			STARTED,   ALIVE,   false,    allow, deny,    deny,    deny
			STARTED,   ALIVE,   true,     deny,  deny,    deny,    allow
			STARTED,   DEAD,    false,    deny,  deny,    deny,    allow
			STARTED,   UNKNOWN, false,    allow, deny,    deny,    confirm
			STOPPING,  ALIVE,   false,    deny,  deny,    deny,    deny
			STOPPING,  ALIVE,   true,     deny,  deny,    deny,    allow
			STOPPING,  DEAD,    false,    deny,  deny,    deny,    allow
			STOPPED,   ALIVE,   true,     deny,  allow,   confirm, deny
			STOPPED,   ALIVE,   false,    deny,  confirm, confirm, deny
			STOPPED,   DEAD,    false,    deny,  allow,   confirm, deny
			STOPPED,   UNKNOWN, false,    deny,  confirm, confirm, deny
			FAILED,    ALIVE,   true,     deny,  allow,   confirm, deny
			FAILED,    ALIVE,   false,    deny,  confirm, confirm, deny
			FAILED,    DEAD,    false,    deny,  allow,   confirm, deny
			FAILED,    UNKNOWN, false,    deny,  allow,   confirm, deny
			COMPLETED, ALIVE,   true,     deny,  deny,    deny,    deny
			ABANDONED, ALIVE,   true,     deny,  deny,    deny,    deny
			UNKNOWN,   ALIVE,   true,     deny,  deny,    deny,    deny
			""")
	void decides(BatchStatus status, NodeLiveness node, boolean finished, String stop, String restart, String abandon,
			String recover) {
		Facts facts = facts(status, node, finished);
		assertThat(outcome(ActionType.STOP, facts)).isEqualTo(stop);
		assertThat(outcome(ActionType.RESTART, facts)).isEqualTo(restart);
		assertThat(outcome(ActionType.ABANDON, facts)).isEqualTo(abandon);
		assertThat(outcome(ActionType.RECOVER, facts)).isEqualTo(recover);
	}

	/** Spring Batch refuses to restart it, so without recovery nobody could ever continue it. */
	@ParameterizedTest
	@CsvSource(textBlock = """
			# status,  node,    latest, RESTART, ABANDON, RECOVER
			STOPPED,   DEAD,    true,   deny,    confirm, allow
			STOPPED,   UNKNOWN, true,   deny,    confirm, confirm
			STOPPED,   ALIVE,   true,   deny,    confirm, deny
			FAILED,    DEAD,    true,   deny,    confirm, allow
			STOPPED,   DEAD,    false,  deny,    deny,    deny
			ABANDONED, DEAD,    true,   deny,    deny,    deny
			""")
	void recoversWhatEndedBeforeItsLastStep(BatchStatus status, NodeLiveness node, boolean latest, String restart,
			String abandon, String recover) {
		Facts facts = new Facts(status, node, false, true, latest, JobPresence.RESTARTABLE, List::of, () -> false);
		assertThat(outcome(ActionType.STOP, facts)).isEqualTo("deny");
		assertThat(outcome(ActionType.RESTART, facts)).isEqualTo(restart);
		assertThat(outcome(ActionType.ABANDON, facts)).isEqualTo(abandon);
		assertThat(outcome(ActionType.RECOVER, facts)).isEqualTo(recover);
	}

	@Test
	void recoversAStepThatWasNotSavedWhenItEnded() {
		Facts facts = new Facts(BatchStatus.FAILED, NodeLiveness.ALIVE, true, true, true, JobPresence.RESTARTABLE,
				List::of, () -> false);
		assertThat(outcome(ActionType.RESTART, facts)).isEqualTo("deny");
		assertThat(outcome(ActionType.RECOVER, facts)).isEqualTo("allow");
	}

	@Test
	void onlyTheLatestAttemptCanBeRestartedOrAbandoned() {
		Facts old = new Facts(BatchStatus.FAILED, NodeLiveness.ALIVE, true, false, false, JobPresence.RESTARTABLE, List::of, () -> false);
		assertThat(outcome(ActionType.RESTART, old)).isEqualTo("deny");
		assertThat(outcome(ActionType.ABANDON, old)).isEqualTo("deny");
	}

	@ParameterizedTest
	@EnumSource(names = "RESTARTABLE", mode = EnumSource.Mode.EXCLUDE)
	void doesNotRestartAJobThatCannotRunHere(JobPresence presence) {
		Facts facts = new Facts(BatchStatus.FAILED, NodeLiveness.ALIVE, true, false, true, presence, List::of, () -> false);
		assertThat(outcome(ActionType.RESTART, facts)).isEqualTo("deny");
		assertThat(outcome(ActionType.ABANDON, facts)).isEqualTo("confirm");
	}

	@Test
	void warnsThatAStoppedTaskletRepeatsItsWork() {
		Facts stopped = new Facts(BatchStatus.STOPPED, NodeLiveness.ALIVE, true, false, true, JobPresence.RESTARTABLE,
				() -> List.of("callBankStep"), () -> false);
		assertThat(ActionPolicy.decide(ActionType.RESTART, stopped).warning()).contains("callBankStep");
	}

	/** The open page asks again and again, and a job may have a thousand partitions. */
	@ParameterizedTest
	@CsvSource(textBlock = """
			FAILED,  true,  RESTARTABLE,  false
			STOPPED, false, RESTARTABLE,  false
			STOPPED, true,  UNKNOWN_JOB,  false
			STOPPED, true,  RESTARTABLE,  true
			STARTED, true,  RESTARTABLE,  false
			""")
	void looksForTaskletsOnlyBeforeARestartThatIsPossible(BatchStatus status, boolean latest, JobPresence presence,
			boolean stepRunning) {
		Facts facts = new Facts(status, NodeLiveness.ALIVE, true, stepRunning, latest, presence, () -> {
			throw new AssertionError("not needed");
		}, () -> false);
		for (ActionType type : ActionType.values()) {
			assertThat(ActionPolicy.decide(type, facts)).isNotNull();
		}
	}

	@Test
	void asksForConfirmationWhenTheStepsCannotBeRead() {
		Facts stopped = new Facts(BatchStatus.STOPPED, NodeLiveness.ALIVE, true, false, true, JobPresence.RESTARTABLE,
				() -> null, () -> false);
		assertThat(ActionPolicy.decide(ActionType.RESTART, stopped).warning()).contains("could not read its steps");
	}

	@Test
	void asksForConfirmationIfStepsWereSavedAfterTheNodeDied() {
		Facts facts = new Facts(BatchStatus.STARTED, NodeLiveness.DEAD, false, true, true, JobPresence.RESTARTABLE,
				List::of, () -> true);
		assertThat(ActionPolicy.decide(ActionType.RECOVER, facts).warning()).contains("remote worker");
	}

}
