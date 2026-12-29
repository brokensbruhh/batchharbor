package io.github.brokensbruhh.batchharbor.action;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.Page;
import org.jspecify.annotations.Nullable;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.jdbc.support.KeyHolder;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * The journal of actions. It is also the lock that keeps two nodes from doing something with
 * the same execution at once: ACTIVE_EXECUTION_ID is unique and set only while the action is
 * in progress.
 */
public class AuditRepository {

	static final int MAX_TEXT_LENGTH = 1000;

	private final JdbcClient jdbc;

	private final TransactionTemplate transaction;

	private final String utcNow;

	private final String table;

	private final String select;

	private final SecretMasker masker;

	public AuditRepository(DataSource dataSource, DatabaseDialect dialect, BatchHarborTables tables,
			SecretMasker masker) {
		JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
		jdbcTemplate.setQueryTimeout((int) ExecutionQueryRepository.QUERY_TIMEOUT.toSeconds());
		this.jdbc = JdbcClient.create(jdbcTemplate);
		this.transaction = new TransactionTemplate(new JdbcTransactionManager(dataSource));
		this.utcNow = dialect.utcNow();
		this.table = tables.audit();
		this.select = "SELECT AUDIT_ID, ACTION_KEY, JOB_EXECUTION_ID, ACTION_TYPE, STATUS, USER_NAME, NODE_ID, REASON, "
				+ "WARNING, MESSAGE, NEW_EXECUTION_ID, REQUESTED_AT, FINISHED_AT FROM " + this.table + " ";
		this.masker = masker;
	}

	/**
	 * Records the action and locks the execution.
	 * @param id gets the id of the record. If it is there after an error, the connection broke during
	 * the commit, and the execution may be locked
	 * @throws org.springframework.dao.DuplicateKeyException if the key is already used or the
	 * execution is locked by another action
	 */
	void begin(ActionRequest request, String nodeId, @Nullable String warning, KeyHolder id) {
		String reason = this.masker.maskText(request.reason(), List.of());
		this.transaction.executeWithoutResult((status) -> this.jdbc
			.sql("INSERT INTO " + this.table + " (ACTION_KEY, JOB_EXECUTION_ID, ACTIVE_EXECUTION_ID, ACTION_TYPE, STATUS, "
					+ "USER_NAME, NODE_ID, REASON, WARNING, REQUESTED_AT) VALUES (?, ?, ?, ?, 'IN_PROGRESS', ?, ?, ?, ?, "
					+ this.utcNow + ")")
			.params(Arrays.asList(request.key(), request.executionId(), request.executionId(), request.type().name(),
					cut(request.user(), 255), nodeId, cut(reason, MAX_TEXT_LENGTH),
					cut(warning, MAX_TEXT_LENGTH)))
			.update(id, "audit_id")); // The driver of PostgreSQL puts the name in quotes.
	}

	/** Records the result and unlocks the execution. Does nothing if that is already done. */
	void finish(String key, ActionStatus result, @Nullable String message, @Nullable Long newExecutionId) {
		this.transaction.executeWithoutResult((status) -> this.jdbc
			.sql("UPDATE " + this.table + " SET ACTIVE_EXECUTION_ID = NULL, STATUS = ?, MESSAGE = ?, NEW_EXECUTION_ID = ?, "
					+ "FINISHED_AT = " + this.utcNow + " WHERE ACTION_KEY = ? AND STATUS = 'IN_PROGRESS'")
			.params(Arrays.asList(result.name(), cut(message, MAX_TEXT_LENGTH), newExecutionId, key))
			.update());
	}

	/** Unlocks the execution and forgets the action, so that its key can be used again. */
	void cancel(String key) {
		this.transaction.executeWithoutResult((status) -> this.jdbc
			.sql("DELETE FROM " + this.table + " WHERE ACTION_KEY = ? AND STATUS = 'IN_PROGRESS'")
			.param(key)
			.update());
	}

	/** The same by id: another request with this key may already have its own record. */
	void cancel(long id) {
		this.transaction.executeWithoutResult((status) -> this.jdbc
			.sql("DELETE FROM " + this.table + " WHERE AUDIT_ID = ? AND STATUS = 'IN_PROGRESS'")
			.param(id)
			.update());
	}

	public Optional<ActionRecord> find(String key) {
		return this.jdbc.sql(this.select + "WHERE ACTION_KEY = ?")
			.param(key)
			.query((rs, rowNum) -> toRecord(rs))
			.optional();
	}

	Optional<ActionRecord> findActive(long executionId) {
		return this.jdbc.sql(this.select + "WHERE ACTIVE_EXECUTION_ID = ?")
			.param(executionId)
			.query((rs, rowNum) -> toRecord(rs))
			.optional();
	}

	/**
	 * Lists actions, newest first.
	 * @param executionId only actions on this execution, null for all
	 * @param cursor the {@link Page#nextCursor()} of the previous page, null for the first
	 */
	public Page<ActionRecord> findPage(@Nullable Long executionId, @Nullable Long cursor, int size) {
		List<ActionRecord> rows = this.jdbc
			.sql(this.select + "WHERE AUDIT_ID < :cursor"
					+ ((executionId != null) ? " AND JOB_EXECUTION_ID = :execution" : "") + " ORDER BY AUDIT_ID DESC LIMIT :limit")
			.param("cursor", (cursor != null) ? cursor : Long.MAX_VALUE)
			.param("execution", executionId)
			.param("limit", size + 1)
			.query((rs, rowNum) -> toRecord(rs))
			.list();
		if (rows.size() <= size) {
			return new Page<>(rows, null);
		}
		return new Page<>(List.copyOf(rows.subList(0, size)), rows.get(size - 1).id());
	}

	private static ActionRecord toRecord(ResultSet rs) throws SQLException {
		long newExecutionId = rs.getLong("NEW_EXECUTION_ID");
		Long newExecution = rs.wasNull() ? null : newExecutionId;
		return new ActionRecord(rs.getLong("AUDIT_ID"), rs.getString("ACTION_KEY"), rs.getLong("JOB_EXECUTION_ID"),
				ActionType.valueOf(rs.getString("ACTION_TYPE")), ActionStatus.valueOf(rs.getString("STATUS")),
				rs.getString("USER_NAME"), rs.getString("NODE_ID"), rs.getString("REASON"), rs.getString("WARNING"),
				rs.getString("MESSAGE"), newExecution, toInstant(rs, "REQUESTED_AT"), toInstant(rs, "FINISHED_AT"));
	}

	private static Instant toInstant(ResultSet rs, String column) throws SQLException {
		LocalDateTime value = rs.getObject(column, LocalDateTime.class);
		return (value != null) ? value.toInstant(ZoneOffset.UTC) : null;
	}

	private static @Nullable String cut(@Nullable String text, int length) {
		return (text != null && text.length() > length) ? text.substring(0, length) : text;
	}

}
