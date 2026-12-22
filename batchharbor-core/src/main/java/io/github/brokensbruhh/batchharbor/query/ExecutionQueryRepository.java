package io.github.brokensbruhh.batchharbor.query;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.BatchStatus;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reads Spring Batch metadata with plain SQL, because the Spring Batch API has no filters
 * and no cursor. Never writes.
 */
public class ExecutionQueryRepository {

	public static final int MAX_PAGE_SIZE = 200;

	private final JdbcClient jdbc;

	private final TransactionTemplate snapshot;

	private final BatchTables tables;

	private final ZoneId batchTimeZone;

	private final Duration staleAfter;

	private final Clock clock;

	private final String state;

	private final String selectSummary;

	/**
	 * @param batchTimeZone time zone of the JVMs that run the jobs: Spring Batch stores local
	 * time without a zone
	 */
	public ExecutionQueryRepository(DataSource dataSource, DatabaseDialect dialect, BatchTables tables,
			ZoneId batchTimeZone, Duration staleAfter, Clock clock) {
		this.jdbc = JdbcClient.create(dataSource);
		this.snapshot = new TransactionTemplate(new JdbcTransactionManager(dataSource));
		this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		this.tables = tables;
		this.batchTimeZone = batchTimeZone;
		this.staleAfter = staleAfter;
		this.clock = clock;
		// An unknown node gives NULL here, which matches neither comparison.
		String age = dialect.heartbeatAgeMillis();
		this.state = "CASE WHEN e.STATUS IN ('STARTING', 'STARTED', 'STOPPING') AND " + age
				+ " > :staleAfter THEN 'STUCK' WHEN e.STATUS IN ('STARTING', 'STARTED') THEN 'RUNNING' "
				+ "WHEN e.STATUS = 'STOPPING' OR (e.STATUS = 'STOPPED' AND x.FINISHED_AT IS NULL AND " + age
				+ " <= :staleAfter) THEN 'STOPPING' ELSE e.STATUS END";
		// The instance always exists, LEFT JOIN only forbids MySQL to start with that table: then it
		// would have to sort the whole history to return one page.
		this.selectSummary = "SELECT " + dialect.keepOrderHint() + "e.JOB_EXECUTION_ID, e.JOB_INSTANCE_ID, i.JOB_NAME, "
				+ "e.STATUS, e.START_TIME, e.END_TIME, e.EXIT_CODE, e.EXIT_MESSAGE, x.FAILURE_CAUSE, x.FINISHED_AT, n.HOST_NAME, n.HEARTBEAT_AT, " + this.state
				+ " AS EXECUTION_STATE" + fromExecutions() + " LEFT JOIN " + tables.jobInstance()
				+ " i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID";
	}

	private String fromExecutions() {
		return " FROM " + this.tables.jobExecution() + " e "
				+ "LEFT JOIN BATCHHARBOR_EXECUTION_NODE x ON x.JOB_EXECUTION_ID = e.JOB_EXECUTION_ID "
				+ "LEFT JOIN BATCHHARBOR_NODE n ON n.NODE_ID = x.NODE_ID";
	}

	/**
	 * Lists executions, newest first.
	 * @param cursor the {@link Page#nextCursor()} of the previous page, null for the first
	 */
	public Page<ExecutionSummary> findExecutions(ExecutionFilter filter, @Nullable Long cursor, int size) {
		if (size < 1 || size > MAX_PAGE_SIZE) {
			throw new IllegalArgumentException("Page size must be between 1 and " + MAX_PAGE_SIZE);
		}
		List<String> conditions = new ArrayList<>();
		Map<String, Object> params = params();
		if (cursor != null) {
			conditions.add("e.JOB_EXECUTION_ID < :cursor");
			params.put("cursor", cursor);
		}
		if (filter.jobName() != null) {
			conditions.add("i.JOB_NAME = :jobName");
			params.put("jobName", filter.jobName());
		}
		if (filter.createdFrom() != null) {
			conditions.add("e.CREATE_TIME >= :createdFrom");
			params.put("createdFrom", toBatchTime(filter.createdFrom()));
		}
		if (filter.createdTo() != null) {
			conditions.add("e.CREATE_TIME < :createdTo");
			params.put("createdTo", toBatchTime(filter.createdTo()));
		}
		if (!filter.states().isEmpty()) {
			// The first condition lets the database use an index on STATUS.
			conditions.add("e.STATUS IN (:statuses)");
			conditions.add(this.state + " IN (:states)");
			params.put("statuses", possibleStatuses(filter.states()));
			params.put("states", names(filter.states()));
		}
		params.put("limit", size + 1);
		String where = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
		List<ExecutionSummary> rows = this.jdbc
			.sql(this.selectSummary + where + " ORDER BY e.JOB_EXECUTION_ID DESC LIMIT :limit")
			.params(params)
			.query((rs, rowNum) -> toSummary(rs))
			.list();
		if (rows.size() <= size) {
			return new Page<>(rows, null);
		}
		List<ExecutionSummary> items = List.copyOf(rows.subList(0, size));
		return new Page<>(items, items.get(size - 1).id());
	}

	/**
	 * Reads everything for the first screen.
	 * @param since how far the counts and the recent executions go back
	 */
	public Dashboard findDashboard(Instant since) {
		return Objects.requireNonNull(this.snapshot.execute((status) -> new Dashboard(countByState(since),
				findLatestExecutionOfEachJob(),
				findExecutions(new ExecutionFilter(null, Set.of(), since, null), null, MAX_PAGE_SIZE),
				findExecutions(ExecutionFilter.ofStates(ExecutionState.STUCK), null, MAX_PAGE_SIZE).items())));
	}

	public Optional<ExecutionDetails> findExecution(long id) {
		return this.jdbc.sql(this.selectSummary + " WHERE e.JOB_EXECUTION_ID = :id")
			.params(params())
			.param("id", id)
			.query((rs, rowNum) -> {
				ExecutionSummary summary = toSummary(rs);
				return new ExecutionDetails(summary, BatchStatus.valueOf(rs.getString("STATUS")), rs.getString("EXIT_CODE"), rs.getString("FAILURE_CAUSE"),
						emptyToNull(rs.getString("EXIT_MESSAGE")), List.of(), List.of(), List.of(), List.of());
			})
			.optional()
			.map((it) -> {
				List<ExecutionDetails.Step> steps = findSteps(it.summary());
				List<ExecutionSummary> attempts = findAttempts(it.summary().instanceId());
				return new ExecutionDetails(it.summary(), it.status(), it.exitCode(), it.failureCause(),
						it.exitMessage(), findParameters(id), steps, findStepsDoneEarlier(id, attempts, steps), attempts);
			})
			// It has been deleted between the queries.
			.filter((it) -> !it.attempts().isEmpty());
	}

	/**
	 * Every job that ever ran, with its latest execution, ordered by name.
	 */
	public List<ExecutionSummary> findLatestExecutionOfEachJob() {
		return this.jdbc
			.sql(this.selectSummary + " JOIN (SELECT MAX(le.JOB_EXECUTION_ID) AS ID FROM " + this.tables.jobExecution()
					+ " le JOIN " + this.tables.jobInstance() + " li ON li.JOB_INSTANCE_ID = le.JOB_INSTANCE_ID "
					+ "GROUP BY li.JOB_NAME) latest ON latest.ID = e.JOB_EXECUTION_ID ORDER BY i.JOB_NAME")
			.params(params())
			.query((rs, rowNum) -> toSummary(rs))
			.list();
	}

	/**
	 * Counts executions by state. Unfinished ones are counted no matter how old they are, so
	 * that an execution stuck for a week does not disappear from the overview.
	 */
	public Map<ExecutionState, Long> countByState(Instant createdFrom) {
		Set<ExecutionState> unfinished = EnumSet.of(ExecutionState.RUNNING, ExecutionState.STOPPING,
				ExecutionState.STUCK);
		Map<ExecutionState, Long> counts = new EnumMap<>(ExecutionState.class);
		for (ExecutionState it : ExecutionState.values()) {
			counts.put(it, 0L);
		}
		this.jdbc
			.sql("SELECT " + this.state + " AS EXECUTION_STATE, COUNT(*) AS TOTAL" + fromExecutions()
					+ " WHERE e.CREATE_TIME >= :createdFrom OR (e.STATUS IN (:statuses) AND " + this.state
					+ " IN (:states)) GROUP BY EXECUTION_STATE")
			.params(params())
			.param("createdFrom", toBatchTime(createdFrom))
			.param("statuses", possibleStatuses(unfinished))
			.param("states", names(unfinished))
			.query((rs) -> {
				counts.put(ExecutionState.valueOf(rs.getString("EXECUTION_STATE")), rs.getLong("TOTAL"));
			});
		return counts;
	}

	private List<ExecutionDetails.Parameter> findParameters(long executionId) {
		return this.jdbc
			.sql("SELECT PARAMETER_NAME, PARAMETER_TYPE, PARAMETER_VALUE, IDENTIFYING FROM "
					+ this.tables.jobExecutionParams() + " WHERE JOB_EXECUTION_ID = :id ORDER BY PARAMETER_NAME")
			.param("id", executionId)
			.query((rs, rowNum) -> new ExecutionDetails.Parameter(rs.getString("PARAMETER_NAME"),
					rs.getString("PARAMETER_TYPE"), rs.getString("PARAMETER_VALUE"),
					"Y".equals(rs.getString("IDENTIFYING"))))
			.list();
	}

	private List<ExecutionDetails.Step> findSteps(ExecutionSummary execution) {
		return this.jdbc
			.sql("SELECT STEP_EXECUTION_ID, STEP_NAME, STATUS, START_TIME, END_TIME, READ_COUNT, WRITE_COUNT, "
					+ "FILTER_COUNT, READ_SKIP_COUNT + PROCESS_SKIP_COUNT + WRITE_SKIP_COUNT AS SKIP_COUNT, "
					+ "COMMIT_COUNT, ROLLBACK_COUNT, EXIT_MESSAGE FROM " + this.tables.stepExecution()
					+ " WHERE JOB_EXECUTION_ID = :id ORDER BY STEP_EXECUTION_ID")
			.param("id", execution.id())
			.query((rs, rowNum) -> {
				Instant startedAt = toInstant(rs, "START_TIME", this.batchTimeZone);
				Instant endedAt = toInstant(rs, "END_TIME", this.batchTimeZone);
				if (startedAt != null && endedAt != null && execution.endedAt() != null
						&& endedAt.isAfter(execution.endedAt())) {
					// Recover has replaced it too.
					endedAt = startedAt.isAfter(execution.endedAt()) ? startedAt : execution.endedAt();
				}
				return new ExecutionDetails.Step(rs.getLong("STEP_EXECUTION_ID"), rs.getString("STEP_NAME"),
						rs.getString("STATUS"), startedAt, endedAt,
						duration(startedAt, endedAt, execution.state().isActive()), rs.getLong("READ_COUNT"),
						rs.getLong("WRITE_COUNT"), rs.getLong("FILTER_COUNT"), rs.getLong("SKIP_COUNT"),
						rs.getLong("COMMIT_COUNT"), rs.getLong("ROLLBACK_COUNT"),
						emptyToNull(rs.getString("EXIT_MESSAGE")));
			})
			.list();
	}

	/** Id of the newest execution of the job instance, empty if its history has been deleted. */
	public Optional<Long> findLatestAttempt(long instanceId) {
		return findAttempts(instanceId).stream().map(ExecutionSummary::id).findFirst();
	}

	private List<ExecutionSummary> findAttempts(long instanceId) {
		return this.jdbc
			.sql(this.selectSummary + " WHERE e.JOB_INSTANCE_ID = :instanceId ORDER BY e.JOB_EXECUTION_ID DESC")
			.params(params())
			.param("instanceId", instanceId)
			.query((rs, rowNum) -> toSummary(rs))
			.list();
	}

	private List<ExecutionDetails.DoneStep> findStepsDoneEarlier(long executionId, List<ExecutionSummary> attempts,
			List<ExecutionDetails.Step> steps) {
		List<Long> earlier = attempts.stream().map(ExecutionSummary::id).filter((it) -> it < executionId).toList();
		if (earlier.isEmpty()) {
			return List.of();
		}
		// Like Spring Batch, looks only at the last execution of every step.
		Map<String, ExecutionDetails.@Nullable DoneStep> done = new LinkedHashMap<>();
		this.jdbc
			.sql("SELECT STEP_NAME, STATUS, JOB_EXECUTION_ID FROM " + this.tables.stepExecution()
					+ " WHERE JOB_EXECUTION_ID IN (:earlier) ORDER BY STEP_EXECUTION_ID")
			.param("earlier", earlier)
			.query((rs) -> {
				String name = rs.getString("STEP_NAME");
				done.put(name, BatchStatus.COMPLETED.name().equals(rs.getString("STATUS"))
						? new ExecutionDetails.DoneStep(name, rs.getLong("JOB_EXECUTION_ID")) : null);
			});
		steps.forEach((it) -> done.remove(it.name()));
		return done.values().stream().filter(Objects::nonNull).toList();
	}

	/**
	 * Names of the jobs by execution id. An execution whose history has been deleted is missing.
	 */
	public Map<Long, String> findJobNames(Collection<Long> executionIds) {
		Map<Long, String> names = new HashMap<>();
		if (!executionIds.isEmpty()) {
			this.jdbc
				.sql("SELECT e.JOB_EXECUTION_ID, i.JOB_NAME FROM " + this.tables.jobExecution() + " e JOIN "
						+ this.tables.jobInstance() + " i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID "
						+ "WHERE e.JOB_EXECUTION_ID IN (:ids)")
				.param("ids", executionIds)
				.query((rs) -> {
					names.put(rs.getLong("JOB_EXECUTION_ID"), rs.getString("JOB_NAME"));
				});
		}
		return names;
	}

	private ExecutionSummary toSummary(ResultSet rs) throws SQLException {
		ExecutionState executionState = ExecutionState.valueOf(rs.getString("EXECUTION_STATE"));
		Instant startedAt = toInstant(rs, "START_TIME", this.batchTimeZone);
		String hostName = rs.getString("HOST_NAME");
		Instant heartbeatAt = toInstant(rs, "HEARTBEAT_AT", ZoneOffset.UTC);
		Instant endedAt = executionState.isActive() ? null
				: realEnd(executionState, startedAt, toInstant(rs, "END_TIME", this.batchTimeZone),
						toInstant(rs, "FINISHED_AT", ZoneOffset.UTC), heartbeatAt);
		ExecutionSummary.Node node = (hostName != null && heartbeatAt != null)
				? new ExecutionSummary.Node(hostName, heartbeatAt) : null;
		return new ExecutionSummary(rs.getLong("JOB_EXECUTION_ID"), rs.getLong("JOB_INSTANCE_ID"),
				rs.getString("JOB_NAME"), executionState, startedAt, endedAt,
				duration(startedAt, endedAt, executionState.isActive()), node);
	}

	/**
	 * Abandon and recover overwrite END_TIME with the action timestamp; fall back to the recorded
	 * finish or last heartbeat time so duration reflects actual execution time.
	 */
	private @Nullable Instant realEnd(ExecutionState state, @Nullable Instant startedAt, @Nullable Instant endedAt,
			@Nullable Instant finishedAt, @Nullable Instant heartbeatAt) {
		Instant lastSeen = (finishedAt != null) ? finishedAt : heartbeatAt;
		if (startedAt == null || endedAt == null || lastSeen == null || !lastSeen.isBefore(endedAt)) {
			return endedAt;
		}
		boolean replaced = state == ExecutionState.ABANDONED
				|| (finishedAt == null && lastSeen.plus(this.staleAfter).isBefore(endedAt));
		if (!replaced) {
			return endedAt;
		}
		return lastSeen.isBefore(startedAt) ? startedAt : lastSeen;
	}

	private @Nullable Duration duration(@Nullable Instant startedAt, @Nullable Instant endedAt, boolean active) {
		if (startedAt == null) {
			return null;
		}
		if (endedAt != null) {
			// Node crashed before recording any progress after start; duration is unknown.
			return endedAt.equals(startedAt) ? null : Duration.between(startedAt, endedAt);
		}
		return active ? Duration.between(startedAt, this.clock.instant()) : null;
	}

	private Map<String, Object> params() {
		Map<String, Object> params = new HashMap<>();
		params.put("staleAfter", this.staleAfter.toMillis());
		return params;
	}

	private LocalDateTime toBatchTime(Instant instant) {
		return LocalDateTime.ofInstant(instant, this.batchTimeZone);
	}

	private static @Nullable Instant toInstant(ResultSet rs, String column, ZoneId zone) throws SQLException {
		LocalDateTime value = rs.getObject(column, LocalDateTime.class);
		return (value != null) ? value.atZone(zone).toInstant() : null;
	}

	private static Set<String> possibleStatuses(Set<ExecutionState> states) {
		return states.stream()
			.flatMap((it) -> it.possibleStatuses().stream())
			.map(BatchStatus::name)
			.collect(Collectors.toSet());
	}

	private static Set<String> names(Set<ExecutionState> states) {
		return states.stream().map(ExecutionState::name).collect(Collectors.toSet());
	}

	private static @Nullable String emptyToNull(@Nullable String value) {
		return (value == null || value.isEmpty()) ? null : value;
	}

}
