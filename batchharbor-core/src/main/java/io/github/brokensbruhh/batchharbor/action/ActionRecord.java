package io.github.brokensbruhh.batchharbor.action;

import java.time.Instant;

import org.jspecify.annotations.Nullable;

/**
 * An entry of the journal.
 *
 * @param warning the risk that the user confirmed
 * @param message why the action was rejected or failed
 * @param newExecutionId the execution started by a restart
 */
public record ActionRecord(long id, String key, long executionId, ActionType type, ActionStatus status, String user,
		String nodeId, @Nullable String reason, @Nullable String warning, @Nullable String message,
		@Nullable Long newExecutionId, Instant requestedAt, @Nullable Instant finishedAt) {
}
