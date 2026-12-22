package io.github.brokensbruhh.batchharbor.action;

import org.jspecify.annotations.Nullable;

/**
 * @param key chosen by the client and unique for every click. A repeated request with the
 * same key returns the first result instead of doing the action again
 * @param user who does it, for the journal
 * @param reason free text for the journal
 * @param confirmation name of the job, required when the action is risky
 */
public record ActionRequest(String key, long executionId, ActionType type, String user, @Nullable String reason,
		@Nullable String confirmation) {
}
