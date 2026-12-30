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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Collectors;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Reads Spring Batch metadata with plain SQL, because the Spring Batch API has no filters
 * and no cursor. Never writes.
 */
public class ExecutionQueryRepository {

	private static final Log logger = LogFactory.getLog(ExecutionQueryRepository.class);

	public static final int MAX_PAGE_SIZE = 200;

	/** A job that a scheduler restarts every minute collects thousands of them. */
	static final int MAX_ATTEMPTS = 50;

	/** After this time the database cancels a query of the console. */
	public static final Duration QUERY_TIMEOUT = Duration.ofSeconds(10);

	/** A job with more instances is found faster by reading the history from the end. */
	private static final int MAX_LISTED_INSTANCES = 1000;

	/** The status alone gives these states, the node does not change them. */
	private static final Set<ExecutionState> SAME_AS_STATUS = EnumSet.of(ExecutionState.COMPLETED,
			ExecutionState.FAILED, ExecutionState.ABANDONED);

	private final JdbcClient jdbc;

	private final TransactionTemplate snapshot;

	private final BatchTables tables;

	private final BatchHarborTables ownTables;

	private final ZoneId batchTimeZone;

	private final NodeHeartbeat heartbeat;

	private final Clock clock;

	private final String heartbeatAge;

	private final String state;

	private final String stuck;

	private final String countByState;

	private final String selectIds;

	private final String selectSummary;

	/**
	 * @param batchTimeZone time zone of the JVMs that run the jobs: Spring Batch stores local
	 * time without a zone
	 */
	public ExecutionQueryRepository(DataSource dataSource, DatabaseDialect dialect, BatchTables tables,
			BatchHarborTables ownTables, ZoneId batchTimeZone, NodeHeartbeat heartbeat, Clock clock) {
		JdbcTemplate jdbcTemplate = new JdbcTemplate(dataSource);
		jdbcTemplate.setQueryTimeout((int) QUERY_TIMEOUT.toSeconds());
		this.jdbc = JdbcClient.create(jdbcTemplate);
		this.snapshot = new TransactionTemplate(new JdbcTransactionManager(dataSource));
		this.snapshot.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
		this.snapshot.setReadOnly(true);
		this.snapshot.setTimeout((int) QUERY_TIMEOUT.toSeconds());
		this.tables = tables;
		this.ownTables = ownTables;
		this.batchTimeZone = batchTimeZone;
		this.heartbeat = heartbeat;
		this.clock = clock;
		// An unknown node gives NULL here, which matches neither comparison.
		this.heartbeatAge = dialect.heartbeatAgeMillis();
		// Spring Batch saves the status before FINISHED_AT is set, unless saving fails.
		this.stuck = "e.STATUS IN ('STARTING', 'STARTED', 'STOPPING') AND (" + this.heartbeatAge
				+ " > :allowedSilence OR x.FINISHED_AT IS NOT NULL)";
		String finished = "WHEN e.STATUS = 'COMPLETED' THEN 'COMPLETED' WHEN e.STATUS = 'FAILED' THEN 'FAILED' "
				+ "WHEN e.STATUS = 'ABANDONED' THEN 'ABANDONED' ELSE 'UNKNOWN' END";
		this.state = "CASE WHEN " + this.stuck + " THEN 'STUCK' WHEN e.STATUS IN ('STARTING', 'STARTED') THEN 'RUNNING' "
				+ "WHEN e.STATUS = 'STOPPING' OR (e.STATUS = 'STOPPED' AND x.FINISHED_AT IS NULL AND "
				+ this.heartbeatAge + " <= :allowedSilence) THEN 'STOPPING' WHEN e.STATUS = 'STOPPED' THEN 'STOPPED' "
				+ finished;
		// The node matters only for these statuses. The other rows are counted without the joins.
		String needsNode = "e.STATUS IN ('STARTING', 'STARTED', 'STOPPING', 'STOPPED')";
		this.countByState = "SELECT CASE " + finished + " AS EXECUTION_STATE, COUNT(*) AS TOTAL FROM "
				+ tables.jobExecution() + " e WHERE e.CREATE_TIME >= :createdFrom AND (e.STATUS IS NULL OR NOT "
				+ needsNode + ") GROUP BY EXECUTION_STATE UNION ALL SELECT " + this.state
				+ " AS EXECUTION_STATE, COUNT(*) AS TOTAL" + fromExecutions() + " WHERE " + needsNode
				+ " AND (e.CREATE_TIME >= :createdFrom OR " + this.state
				+ " IN ('RUNNING', 'STOPPING', 'STUCK')) GROUP BY EXECUTION_STATE";
		this.selectIds = "SELECT " + dialect.keepOrderHint() + dialect.straightJoin() + "e.JOB_EXECUTION_ID AS ID";
		// The instance always exists, LEFT JOIN only forbids MySQL to start with that table: then it
		// would have to sort the whole history to return one page.
		this.selectSummary = "SELECT " + dialect.keepOrderHint() + "e.JOB_EXECUTION_ID, e.JOB_INSTANCE_ID, i.JOB_NAME, "
				+ "e.STATUS, e.START_TIME, e.END_TIME, e.EXIT_CODE, e.EXIT_MESSAGE, x.FAILURE_CAUSE, x.FINISHED_AT, n.HOST_NAME, n.HEARTBEAT_AT, " + this.state
				+ " AS EXECUTION_STATE" + fromExecutions() + " LEFT JOIN " + tables.jobInstance()
				+ " i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID";
	}

	private String fromExecutions() {
		return " FROM " + this.tables.jobExecution() + " e LEFT JOIN " + this.ownTables.executionNode()
				+ " x ON x.JOB_EXECUTION_ID = e.JOB_EXECUTION_ID LEFT JOIN " + this.ownTables.node()
				+ " n ON n.NODE_ID = x.NODE_ID";
	}

	/**
	 * Lists executions, newest first.
	 * @param cursor the {@link Page#nextCursor()} of the previous page, null for the first
	 */
	public Page<ExecutionSummary> findExecutions(ExecutionFilter filter, @Nullable Long cursor, int size) {
		if (size < 1 || size > MAX_PAGE_SIZE) {
			throw new IllegalArgumentException("Page size must be between 1 and " + MAX_PAGE_SIZE);
		}
		String from = " FROM " + this.tables.jobExecution() + " e";
		List<String> conditions = new ArrayList<>();
		Map<String, Object> params = params();
		if (!filter.states().isEmpty()) {
			// The first condition lets the database use an index on STATUS.
			String statuses = "e.STATUS IN (" + literals(possibleStatuses(filter.states())) + ")";
			conditions.add(filter.states().contains(ExecutionState.UNKNOWN) ? "(" + statuses
					+ " OR e.STATUS IS NULL OR e.STATUS NOT IN ("
					+ literals(possibleStatuses(EnumSet.allOf(ExecutionState.class))) + "))" : statuses);
			if (!SAME_AS_STATUS.containsAll(filter.states())) {
				from = fromExecutions();
				conditions.add(this.state + " IN (" + literals(filter.states()) + ")");
			}
		}
		if (filter.jobName() != null) {
			if (hasManyInstances(filter.jobName())) {
				from += " LEFT JOIN " + this.tables.jobInstance() + " i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID";
				conditions.add("i.JOB_NAME = :jobName");
				params.put("jobName", filter.jobName());
			}
			else {
				// By name PostgreSQL cannot tell a rare job from a usual one and reads the whole history.
				List<Long> instances = findInstances(filter.jobName());
				if (instances.isEmpty()) {
					return new Page<>(List.of(), null);
				}
				conditions.add("e.JOB_INSTANCE_ID IN (:instances)");
				params.put("instances", instances);
			}
		}
		if (cursor != null) {
			conditions.add("e.JOB_EXECUTION_ID < :cursor");
			params.put("cursor", cursor);
		}
		if (filter.createdFrom() != null) {
			conditions.add("e.CREATE_TIME >= :createdFrom");
			params.put("createdFrom", toBatchTime(filter.createdFrom()));
		}
		if (filter.createdTo() != null) {
			conditions.add("e.CREATE_TIME < :createdTo");
			params.put("createdTo", toBatchTime(filter.createdTo()));
		}
		params.put("limit", size + 1);
		String where = conditions.isEmpty() ? "" : " WHERE " + String.join(" AND ", conditions);
		// The page is cut before the other columns are read: the database may have to sort the ids.
		List<ExecutionSummary> rows = this.jdbc
			.sql(this.selectSummary + " JOIN (" + this.selectIds + from + where
					+ " ORDER BY e.JOB_EXECUTION_ID DESC LIMIT :limit) page ON page.ID = e.JOB_EXECUTION_ID "
					+ "ORDER BY e.JOB_EXECUTION_ID DESC")
			.params(params)
			.query((rs, rowNum) -> toSummary(rs))
			.list();
		if (rows.size() <= size) {
			return new Page<>(rows, null);
		}
		List<ExecutionSummary> items = List.copyOf(rows.subList(0, size));
		return new Page<>(items, items.get(size - 1).id());
	}

	/** Reads only the beginning of the unique index on JOB_NAME and JOB_KEY. */
	private boolean hasManyInstances(String jobName) {
		return this.jdbc
			.sql("SELECT COUNT(*) FROM (SELECT JOB_KEY FROM " + this.tables.jobInstance()
					+ " WHERE JOB_NAME = :jobName ORDER BY JOB_KEY LIMIT " + (MAX_LISTED_INSTANCES + 1) + ") k")
			.param("jobName", jobName)
			.query(Long.class)
			.single() > MAX_LISTED_INSTANCES;
	}

	private List<Long> findInstances(String jobName) {
		return this.jdbc
			.sql("SELECT JOB_INSTANCE_ID FROM " + this.tables.jobInstance() + " WHERE JOB_NAME = :jobName")
			.param("jobName", jobName)
			.query(Long.class)
			.list();
	}

	/**
	 * Reads everything for the first screen.
	 * @param since how far the counts and the recent executions go back
	 */
	public Dashboard findDashboard(Instant since) {
		return Objects.requireNonNull(
				this.snapshot.execute((status) -> toDashboard(since, findLatestExecutionOfEachJob())));
	}

	private Dashboard toDashboard(Instant since, List<ExecutionSummary> jobs) {
		Map<ExecutionState, Long> counts = countByState(since);
		// Without an index on STATUS this list costs a scan of the whole history.
		List<ExecutionSummary> stuck = (counts.get(ExecutionState.STUCK) > 0)
				? findExecutions(ExecutionFilter.ofStates(ExecutionState.STUCK), null, MAX_PAGE_SIZE).items()
				: List.of();
		return new Dashboard(counts, jobs,
				findExecutions(new ExecutionFilter(null, Set.of(), since, null), null, MAX_PAGE_SIZE), stuck);
	}

	/**
	 * Returns a dashboard reader that caches the latest execution id per job between polls and
	 * scans only recent ids. Safe for concurrent calls.
	 */
	public DashboardReader dashboardReader() {
		return new DashboardReader();
	}

	public Optional<ExecutionDetails> findExecution(long id) {
		return this.jdbc.sql(this.selectSummary + " WHERE e.JOB_EXECUTION_ID = :id")
			.params(params())
			.param("id", id)
			.query((rs, rowNum) -> {
				ExecutionSummary summary = toSummary(rs);
				return new ExecutionDetails(summary, toStatus(rs.getString("STATUS")), rs.getString("EXIT_CODE"),
						rs.getString("FAILURE_CAUSE"), emptyToNull(rs.getString("EXIT_MESSAGE")), List.of(), List.of(),
						List.of(), List.of(), 0, 0);
			})
			.optional()
			.map((it) -> {
				List<ExecutionDetails.Step> steps = findSteps(it.summary());
				List<ExecutionSummary> attempts = findAttempts(it.summary().instanceId());
				AttemptNumber number = attemptNumber(it.summary(), attempts);
				List<ExecutionDetails.DoneStep> doneEarlier = (number.attempt() > 1)
						? findStepsDoneEarlier(it.summary(), steps) : List.of();
				return new ExecutionDetails(it.summary(), it.status(), it.exitCode(), it.failureCause(),
						it.exitMessage(), findParameters(id), steps, doneEarlier, attempts, number.attempt(),
						number.total());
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

	/** Only looks at unfinished executions, so it stays cheap on a long history. */
	public long countStuck() {
		return this.jdbc
			.sql("SELECT COUNT(*)" + fromExecutions()
					+ " WHERE " + this.stuck)
			.params(params())
			.query(Long.class)
			.single();
	}

	/**
	 * Counts executions by state. Unfinished ones are counted no matter how old they are, so
	 * that an execution stuck for a week does not disappear from the overview.
	 */
	public Map<ExecutionState, Long> countByState(Instant createdFrom) {
		Map<ExecutionState, Long> counts = new EnumMap<>(ExecutionState.class);
		for (ExecutionState it : ExecutionState.values()) {
			counts.put(it, 0L);
		}
		this.jdbc.sql(this.countByState)
			.params(params())
			.param("createdFrom", toBatchTime(createdFrom))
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
			.sql("SELECT STEP_EXECUTION_ID, STEP_NAME, STATUS, EXIT_CODE, START_TIME, END_TIME, READ_COUNT, "
					+ "WRITE_COUNT, FILTER_COUNT, READ_SKIP_COUNT + PROCESS_SKIP_COUNT + WRITE_SKIP_COUNT AS SKIP_COUNT, "
					+ "COMMIT_COUNT, ROLLBACK_COUNT, EXIT_MESSAGE FROM " + this.tables.stepExecution()
					+ " WHERE JOB_EXECUTION_ID = :id ORDER BY STEP_EXECUTION_ID")
			.param("id", execution.id())
			.query((rs, rowNum) -> {
				BatchStatus status = toStatus(rs.getString("STATUS"));
				String exitCode = rs.getString("EXIT_CODE");
				Instant startedAt = toInstant(rs, "START_TIME", this.batchTimeZone);
				Instant savedEnd = toInstant(rs, "END_TIME", this.batchTimeZone);
				Instant endedAt = savedEnd;
				// Recover fails a running step and writes its end, but the exit code stays as it was at the start.
				boolean recovered = status == BatchStatus.FAILED
						&& ExitStatus.EXECUTING.getExitCode().equals(exitCode);
				if (recovered && startedAt != null && endedAt != null && execution.endedAt() != null
						&& endedAt.isAfter(execution.endedAt())) {
					endedAt = startedAt.isAfter(execution.endedAt()) ? startedAt : execution.endedAt();
				}
				return new ExecutionDetails.Step(rs.getLong("STEP_EXECUTION_ID"), rs.getString("STEP_NAME"),
						status.name(), exitCode, startedAt, endedAt,
						duration(startedAt, endedAt, savedEnd, execution.state().isActive()),
						rs.getLong("READ_COUNT"), rs.getLong("WRITE_COUNT"), rs.getLong("FILTER_COUNT"),
						rs.getLong("SKIP_COUNT"), rs.getLong("COMMIT_COUNT"), rs.getLong("ROLLBACK_COUNT"),
						emptyToNull(rs.getString("EXIT_MESSAGE")));
			})
			.list();
	}

	/**
	 * When a step of the execution was last saved. Failed steps do not count: recover saves them too.
	 */
	public Optional<Instant> findLastStepUpdate(long executionId) {
		return this.jdbc
			.sql("SELECT MAX(LAST_UPDATED) AS LAST_UPDATED FROM " + this.tables.stepExecution()
					+ " WHERE JOB_EXECUTION_ID = :id AND STATUS IN ('STARTING', 'STARTED', 'STOPPING', 'COMPLETED')")
			.param("id", executionId)
			.query((rs, rowNum) -> Optional.ofNullable(toInstant(rs, "LAST_UPDATED", this.batchTimeZone)))
			.single();
	}

	/** Id of the newest execution of the job instance, empty if its history has been deleted. */
	public Optional<Long> findLatestAttempt(long instanceId) {
		return this.jdbc
			.sql("SELECT JOB_EXECUTION_ID FROM " + this.tables.jobExecution()
					+ " WHERE JOB_INSTANCE_ID = :instanceId ORDER BY JOB_EXECUTION_ID DESC LIMIT 1")
			.param("instanceId", instanceId)
			.query(Long.class)
			.optional();
	}

	private List<ExecutionSummary> findAttempts(long instanceId) {
		return this.jdbc
			.sql(this.selectSummary
					+ " WHERE e.JOB_INSTANCE_ID = :instanceId ORDER BY e.JOB_EXECUTION_ID DESC LIMIT :limit")
			.params(params())
			.param("instanceId", instanceId)
			.param("limit", MAX_ATTEMPTS)
			.query((rs, rowNum) -> toSummary(rs))
			.list();
	}

	private AttemptNumber attemptNumber(ExecutionSummary execution, List<ExecutionSummary> attempts) {
		if (attempts.size() < MAX_ATTEMPTS) {
			long attempt = attempts.stream().filter((it) -> it.id() <= execution.id()).count();
			return new AttemptNumber(attempt, attempts.size());
		}
		return this.jdbc
			.sql("SELECT COUNT(CASE WHEN JOB_EXECUTION_ID <= :id THEN 1 END) AS ATTEMPT, COUNT(*) AS TOTAL FROM "
					+ this.tables.jobExecution() + " WHERE JOB_INSTANCE_ID = :instanceId")
			.param("id", execution.id())
			.param("instanceId", execution.instanceId())
			.query((rs, rowNum) -> new AttemptNumber(rs.getLong("ATTEMPT"), rs.getLong("TOTAL")))
			.single();
	}

	private List<ExecutionDetails.DoneStep> findStepsDoneEarlier(ExecutionSummary execution,
			List<ExecutionDetails.Step> steps) {
		Set<String> repeated = steps.stream().map(ExecutionDetails.Step::name).collect(Collectors.toSet());
		// Like Spring Batch, looks only at the last execution of every step.
		return this.jdbc
			.sql("SELECT s.STEP_NAME, s.JOB_EXECUTION_ID FROM " + this.tables.stepExecution()
					+ " s JOIN (SELECT MIN(p.STEP_EXECUTION_ID) AS FIRST_ID, MAX(p.STEP_EXECUTION_ID) AS LAST_ID FROM "
					+ this.tables.jobExecution() + " e JOIN " + this.tables.stepExecution()
					+ " p ON p.JOB_EXECUTION_ID = e.JOB_EXECUTION_ID WHERE e.JOB_INSTANCE_ID = :instanceId "
					+ "AND e.JOB_EXECUTION_ID < :id GROUP BY p.STEP_NAME) l ON l.LAST_ID = s.STEP_EXECUTION_ID "
					+ "WHERE s.STATUS = 'COMPLETED' ORDER BY l.FIRST_ID")
			.param("instanceId", execution.instanceId())
			.param("id", execution.id())
			.query((rs, rowNum) -> new ExecutionDetails.DoneStep(rs.getString("STEP_NAME"),
					rs.getLong("JOB_EXECUTION_ID")))
			.list()
			.stream()
			.filter((it) -> !repeated.contains(it.name()))
			.toList();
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
		Instant finishedAt = toInstant(rs, "FINISHED_AT", ZoneOffset.UTC);
		Instant savedEnd = toInstant(rs, "END_TIME", this.batchTimeZone);
		Instant endedAt = executionState.isActive() ? null
				: (executionState == ExecutionState.STUCK && finishedAt != null) ? finishedAt
				: realEnd(executionState, startedAt, savedEnd, finishedAt, heartbeatAt);
		ExecutionSummary.Node node = (hostName != null && heartbeatAt != null)
				? new ExecutionSummary.Node(hostName, heartbeatAt) : null;
		return new ExecutionSummary(rs.getLong("JOB_EXECUTION_ID"), rs.getLong("JOB_INSTANCE_ID"),
				rs.getString("JOB_NAME"), executionState, startedAt, endedAt,
				duration(startedAt, endedAt, savedEnd, executionState.isActive()), node);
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
		// With a wrong time zone in the settings both times of Spring Batch are shifted.
		boolean comparable = finishedAt == null
				|| (state == ExecutionState.FAILED && !finishedAt.isBefore(startedAt));
		boolean replaced = state == ExecutionState.ABANDONED
				|| (comparable && lastSeen.plus(this.heartbeat.staleAfter()).isBefore(endedAt));
		if (!replaced) {
			return endedAt;
		}
		return lastSeen.isBefore(startedAt) ? startedAt : lastSeen;
	}

	private @Nullable Duration duration(@Nullable Instant startedAt, @Nullable Instant endedAt,
			@Nullable Instant savedEnd, boolean active) {
		if (startedAt == null) {
			return null;
		}
		if (endedAt != null) {
			// The node died before its first heartbeat after the start, so nobody knows the real end.
			boolean unknown = endedAt.equals(startedAt) && !endedAt.equals(savedEnd);
			return unknown ? null : Duration.between(startedAt, endedAt);
		}
		return active ? Duration.between(startedAt, this.clock.instant()) : null;
	}

	private Map<String, Object> params() {
		Map<String, Object> params = new HashMap<>();
		params.put("allowedSilence", this.heartbeat.allowedSilence().toMillis());
		return params;
	}

	private LocalDateTime toBatchTime(Instant instant) {
		return LocalDateTime.ofInstant(instant, this.batchTimeZone);
	}

	private static @Nullable Instant toInstant(ResultSet rs, String column, ZoneId zone) throws SQLException {
		LocalDateTime value = rs.getObject(column, LocalDateTime.class);
		return (value != null) ? value.atZone(zone).toInstant() : null;
	}

	/** The status may have been changed by hand, with a typo. Spring Batch cannot read such an execution. */
	private static BatchStatus toStatus(@Nullable String value) {
		for (BatchStatus status : BatchStatus.values()) {
			if (status.name().equals(value)) {
				return status;
			}
		}
		return BatchStatus.UNKNOWN;
	}

	private static Set<BatchStatus> possibleStatuses(Set<ExecutionState> states) {
		return states.stream().flatMap((it) -> it.possibleStatuses().stream()).collect(Collectors.toSet());
	}

	/** Not parameters: PostgreSQL may reuse a plan made without their values, and it is a bad one here. */
	private static String literals(Set<? extends Enum<?>> values) {
		return values.stream().map((it) -> "'" + it.name() + "'").sorted().collect(Collectors.joining(", "));
	}

	private Map<String, Long> findLatestIdsSince(long fromId) {
		Map<String, Long> latest = new HashMap<>();
		this.jdbc
			.sql("SELECT i.JOB_NAME, MAX(e.JOB_EXECUTION_ID) AS ID FROM " + this.tables.jobExecution() + " e JOIN "
					+ this.tables.jobInstance() + " i ON i.JOB_INSTANCE_ID = e.JOB_INSTANCE_ID "
					+ "WHERE e.JOB_EXECUTION_ID > :fromId GROUP BY i.JOB_NAME")
			.param("fromId", fromId)
			.query((rs) -> {
				latest.put(rs.getString("JOB_NAME"), rs.getLong("ID"));
			});
		return latest;
	}

	private long findNewestId() {
		return this.jdbc.sql("SELECT COALESCE(MAX(JOB_EXECUTION_ID), 0) FROM " + this.tables.jobExecution())
			.query(Long.class)
			.single();
	}

	private List<ExecutionSummary> findSummariesByIds(Collection<Long> ids) {
		return this.jdbc.sql(this.selectSummary + " WHERE e.JOB_EXECUTION_ID IN (:ids) ORDER BY i.JOB_NAME")
			.params(params())
			.param("ids", List.copyOf(ids))
			.query((rs, rowNum) -> toSummary(rs))
			.list();
	}

	private static @Nullable String emptyToNull(@Nullable String value) {
		return (value == null || value.isEmpty()) ? null : value;
	}

	private record AttemptNumber(long attempt, long total) {
	}

	/**
	 * Reads dashboards incrementally by keeping the latest execution id per job and fetching
	 * their current rows by id. Does a full scan every 5 minutes or if a cached row was deleted.
	 * A scan that takes too long is not repeated until the next 5 minutes pass.
	 */
	public final class DashboardReader {

		private static final long DELTA_LOOKBACK = 1000L;

		/** How many of the newest ids to search for jobs if the full scan never succeeded. */
		private static final long PARTIAL_LOOKBACK = 100_000L;

		private static final Duration FULL_SYNC_INTERVAL = Duration.ofMinutes(5);

		private long watermarkId;

		private Map<String, Long> latestIdsByJob = Map.of();

		private @Nullable Instant fullSyncAt;

		private DashboardReader() {
		}

		public synchronized Dashboard read(Instant since) {
			Instant now = ExecutionQueryRepository.this.clock.instant();
			boolean partial = false;
			if (this.fullSyncAt == null || !now.isBefore(this.fullSyncAt.plus(FULL_SYNC_INTERVAL))) {
				partial = !findAllJobs(now);
			}
			Dashboard dashboard = readChanges(since, partial);
			if (dashboard == null) {
				findAllJobs(now);
				dashboard = readChanges(since, true);
			}
			return Objects.requireNonNull(dashboard);
		}

		/**
		 * Scans the whole history. The scan has a time limit of its own: a slow one leaves enough
		 * time for the rest of the dashboard, and its result stays if the rest is slow.
		 * @return false if the scan took too long
		 */
		private boolean findAllJobs(Instant now) {
			boolean found = true;
			try {
				remember(findLatestExecutionOfEachJob(), 0L);
			}
			catch (QueryTimeoutException ex) {
				logger.warn("BatchHarbor could not read the whole job history in " + QUERY_TIMEOUT.toSeconds()
						+ " seconds and will try again in " + FULL_SYNC_INTERVAL.toMinutes()
						+ " minutes. Until then jobs without recent runs may be missing from the list");
				if (this.fullSyncAt == null) {
					this.watermarkId = Math.max(0L, findNewestId() - PARTIAL_LOOKBACK);
				}
				found = false;
			}
			this.fullSyncAt = now;
			return found;
		}

		/**
		 * @param partial whether to leave out the jobs whose latest execution has been deleted
		 * @return null if there are such jobs and the list must be complete
		 */
		private @Nullable Dashboard readChanges(Instant since, boolean partial) {
			Map<String, Long> ids = new HashMap<>(this.latestIdsByJob);
			long fromId = Math.max(0L, this.watermarkId - DELTA_LOOKBACK);
			Dashboard dashboard = ExecutionQueryRepository.this.snapshot.execute((status) -> {
				findLatestIdsSince(fromId).forEach((job, id) -> ids.merge(job, id, Math::max));
				List<ExecutionSummary> jobs = ids.isEmpty() ? List.of() : findSummariesByIds(ids.values());
				return (partial || jobs.size() == ids.size()) ? toDashboard(since, jobs) : null;
			});
			if (dashboard != null) {
				// The watermark stays if the newest executions were deleted. From a lower one the next
				// read would search the whole history.
				remember(dashboard.jobs(), this.watermarkId);
			}
			return dashboard;
		}

		private void remember(List<ExecutionSummary> jobs, long lowestWatermark) {
			Map<String, Long> ids = new HashMap<>();
			long newest = lowestWatermark;
			for (ExecutionSummary job : jobs) {
				ids.merge(job.jobName(), job.id(), Math::max);
				newest = Math.max(newest, job.id());
			}
			this.latestIdsByJob = ids;
			this.watermarkId = newest;
		}

	}

}
