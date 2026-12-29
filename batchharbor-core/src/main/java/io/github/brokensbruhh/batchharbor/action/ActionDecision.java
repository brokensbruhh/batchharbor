package io.github.brokensbruhh.batchharbor.action;

import org.jspecify.annotations.Nullable;

/**
 * Whether an action is possible now.
 *
 * @param reason why it is not possible
 * @param warning what may go wrong. The user has to confirm it
 * @param note what is good to know before the action. There is nothing to confirm
 */
public record ActionDecision(ActionType type, boolean allowed, @Nullable String reason, @Nullable String warning,
		@Nullable String note) {

	static ActionDecision allow(ActionType type) {
		return new ActionDecision(type, true, null, null, null);
	}

	static ActionDecision confirm(ActionType type, String warning) {
		return new ActionDecision(type, true, null, warning, null);
	}

	static ActionDecision deny(ActionType type, String reason) {
		return new ActionDecision(type, false, reason, null, null);
	}

}
