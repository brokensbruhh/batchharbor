package io.github.brokensbruhh.batchharbor.query;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.cleanup.NodeCleanup;
import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import org.springframework.batch.core.BatchStatus;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.within;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

/**
 * Uses a table prefix and a time zone that differ from the defaults on purpose.
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
abstract class AbstractExecutionQueryRepositoryTests {

	private static final String PREFIX = "ACME.BATCH_";

	private static final BatchHarborTables OWN_TABLES = BatchHarborTables.nextTo(PREFIX);

	private static final NodeHeartbeat HEARTBEAT = new NodeHeartbeat(mock(NodeRepository.class), Duration.ofSeconds(10),
			Duration.ofSeconds(60));

	/** UTC-9 or UTC-10, unlikely to be the zone of the machine that runs the tests. */
	private static final ZoneId ZONE = ZoneId.of("America/Adak");

	private static final LocalDateTime START = LocalDateTime.of(2026, 12, 21, 2, 0);

	private static final Instant NOW = Instant.parse("2026-12-21T12:10:00Z");

	private BatchFixture batch;

	private ExecutionQueryRepository queries;

	abstract DataSource dataSource();

	@BeforeAll
	void createSchema() {
		this.batch = new BatchFixture(dataSource(), PREFIX);
		this.batch.createSchema();
		this.queries = new ExecutionQueryRepository(dataSource(), DatabaseDialect.detect(dataSource()),
				new BatchTables(PREFIX), OWN_TABLES, ZONE, HEARTBEAT, Clock.fixed(NOW, ZoneOffset.UTC));
	}

	@BeforeEach
	void clear() {
		this.batch.clear();
	}

	@Test
	void stateTakesTheNodeIntoAccount() {
		Map<Long, ExecutionState> expected = Map.ofEntries(
				Map.entry(withNode("STARTED", 5, false), ExecutionState.RUNNING),
				Map.entry(withNode("STARTING", 5, false), ExecutionState.RUNNING),
				Map.entry(this.batch.execution("job", "STARTED"), ExecutionState.RUNNING),
				Map.entry(withNode("STARTED", 120, false), ExecutionState.STUCK),
				Map.entry(withNode("STOPPING", 120, false), ExecutionState.STUCK),
				Map.entry(withNode("STARTED", 5, true), ExecutionState.STUCK),
				Map.entry(withNode("STOPPING", 5, false), ExecutionState.STOPPING),
				Map.entry(withNode("STOPPED", 5, false), ExecutionState.STOPPING),
				Map.entry(withNode("STOPPED", 5, true), ExecutionState.STOPPED),
				Map.entry(withNode("STOPPED", 120, false), ExecutionState.STOPPED),
				Map.entry(this.batch.execution("job", "STOPPED"), ExecutionState.STOPPED),
				Map.entry(withNode("COMPLETED", 120, true), ExecutionState.COMPLETED),
				Map.entry(withNode("FAILED", 5, true), ExecutionState.FAILED),
				Map.entry(this.batch.execution("job", "ABANDONED"), ExecutionState.ABANDONED),
				Map.entry(this.batch.execution("job", "UNKNOWN"), ExecutionState.UNKNOWN));

		assertThat(list(ExecutionFilter.all())).hasSameSizeAs(expected.entrySet())
			.allSatisfy((it) -> assertThat(it.state()).as("execution " + it.id()).isEqualTo(expected.get(it.id())));
		for (ExecutionState state : ExecutionState.values()) {
			assertThat(list(ExecutionFilter.ofStates(state))).as("filter " + state)
				.extracting(ExecutionSummary::id)
				.containsExactlyInAnyOrderElementsOf(
						expected.keySet().stream().filter((id) -> expected.get(id) == state).toList());
		}
		Set<ExecutionState> mixed = EnumSet.of(ExecutionState.FAILED, ExecutionState.STUCK, ExecutionState.UNKNOWN);
		assertThat(list(new ExecutionFilter(null, mixed, null, null))).extracting(ExecutionSummary::id)
			.containsExactlyInAnyOrderElementsOf(
					expected.keySet().stream().filter((id) -> mixed.contains(expected.get(id))).toList());
		assertThat(this.queries.countStuck()).isEqualTo(3L);
		Instant start = START.atZone(ZONE).toInstant();
		Map<ExecutionState, Long> recent = this.queries.countByState(start);
		Map<ExecutionState, Long> old = this.queries.countByState(start.plusSeconds(1));
		for (ExecutionState state : ExecutionState.values()) {
			long count = expected.values().stream().filter((it) -> it == state).count();
			assertThat(recent).as("all are recent").containsEntry(state, count);
			assertThat(old).as("all are old").containsEntry(state,
					(state.isActive() || state == ExecutionState.STUCK) ? count : 0L);
		}
	}

	/** A typo after a manual fix with SQL. Spring Batch cannot read such an execution at all. */
	@Test
	void statusThatSpringBatchDoesNotHaveIsUnknown() {
		long typo = this.batch.execution("import", "FAIL");
		this.batch.step(typo, "load", "DONE", START, START);
		long empty = this.batch.execution("export", null);
		long failed = this.batch.execution("cleanup", "FAILED");

		Dashboard dashboard = this.queries.findDashboard(START.atZone(ZONE).toInstant().minus(1, ChronoUnit.DAYS));
		assertThat(dashboard.jobs()).extracting(ExecutionSummary::state)
			.containsExactly(ExecutionState.FAILED, ExecutionState.UNKNOWN, ExecutionState.UNKNOWN);
		assertThat(dashboard.counts()).containsEntry(ExecutionState.UNKNOWN, 2L);
		assertThat(list(ExecutionFilter.ofStates(ExecutionState.UNKNOWN))).extracting(ExecutionSummary::id)
			.containsExactly(empty, typo);
		assertThat(list(new ExecutionFilter(null, EnumSet.allOf(ExecutionState.class), null, null)))
			.extracting(ExecutionSummary::id)
			.containsExactly(failed, empty, typo);
		ExecutionDetails details = this.queries.findExecution(typo).orElseThrow();
		assertThat(details.status()).isEqualTo(BatchStatus.UNKNOWN);
		assertThat(details.steps().get(0).status()).isEqualTo("UNKNOWN");
	}

	private long withNode(String status, int heartbeatAgeSeconds, boolean finished) {
		long id = this.batch.execution("job", status);
		this.batch.node(id, heartbeatAgeSeconds, finished);
		return id;
	}

	private List<ExecutionSummary> list(ExecutionFilter filter) {
		return this.queries.findExecutions(filter, null, 100).items();
	}

	@Test
	void cursorVisitsEveryExecutionOnceEvenWhenNewOnesAppear() {
		List<Long> ids = new ArrayList<>();
		for (int i = 0; i < 7; i++) {
			ids.add(0, this.batch.execution("job", "COMPLETED"));
		}

		List<Long> visited = new ArrayList<>();
		List<Integer> sizes = new ArrayList<>();
		Long cursor = null;
		do {
			Page<ExecutionSummary> page = this.queries.findExecutions(ExecutionFilter.all(), cursor, 3);
			page.items().forEach((it) -> visited.add(it.id()));
			sizes.add(page.items().size());
			cursor = page.nextCursor();
			this.batch.execution("job", "COMPLETED");
		}
		while (cursor != null);

		assertThat(visited).isEqualTo(ids);
		assertThat(sizes).containsExactly(3, 3, 1);
	}

	@Test
	void lastFullPageHasNoCursor() {
		this.batch.execution("job", "COMPLETED");
		this.batch.execution("job", "COMPLETED");
		assertThat(this.queries.findExecutions(ExecutionFilter.all(), null, 2).nextCursor()).isNull();
	}

	@Test
	void pageSizeIsLimited() {
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.queries.findExecutions(ExecutionFilter.all(), null, 201));
		assertThatIllegalArgumentException()
			.isThrownBy(() -> this.queries.findExecutions(ExecutionFilter.all(), null, 0));
	}

	@Test
	void filtersCombineAndTreatJobNameAsData() {
		long wanted = this.batch.execution(this.batch.instance("import"), "FAILED", START, START);
		this.batch.execution(this.batch.instance("import"), "FAILED", START.minusSeconds(1), START);
		this.batch.execution(this.batch.instance("import"), "FAILED", START.plusHours(1), START);
		this.batch.execution(this.batch.instance("import"), "COMPLETED", START, START);
		this.batch.execution(this.batch.instance("export"), "FAILED", START, START);
		Instant from = START.atZone(ZONE).toInstant();

		assertThat(list(new ExecutionFilter("import", Set.of(ExecutionState.FAILED), from,
				from.plus(1, ChronoUnit.HOURS))))
			.extracting(ExecutionSummary::id)
			.containsExactly(wanted);
		assertThat(list(new ExecutionFilter("' OR '1'='1", Set.of(), null, null))).isEmpty();
	}

	/** A job with up to 1000 instances is found by them, other jobs by reading the history from the end. */
	@Test
	void jobFilterWorksForFewAndForManyInstances() {
		long rare = this.batch.execution("rare", "FAILED");
		this.batch.executions("frequent", 1000);
		assertThat(countPages("frequent")).isEqualTo(1000);
		long failed = this.batch.execution("frequent", "FAILED");
		this.batch.executions("other", 1);

		assertThat(countPages("frequent")).isEqualTo(1001);
		assertThat(list(new ExecutionFilter("frequent", Set.of(), null, null)).get(0).id()).isEqualTo(failed);
		assertThat(list(new ExecutionFilter("frequent", Set.of(ExecutionState.FAILED), null, null)))
			.extracting(ExecutionSummary::id)
			.containsExactly(failed);
		assertThat(list(new ExecutionFilter("rare", Set.of(), null, null))).extracting(ExecutionSummary::id)
			.containsExactly(rare);
	}

	private int countPages(String jobName) {
		Set<Long> ids = new HashSet<>();
		int rows = 0;
		Long cursor = null;
		do {
			Page<ExecutionSummary> page = this.queries.findExecutions(new ExecutionFilter(jobName, Set.of(), null, null),
					cursor, 200);
			assertThat(page.items()).extracting(ExecutionSummary::jobName).containsOnly(jobName);
			page.items().forEach((it) -> ids.add(it.id()));
			rows += page.items().size();
			cursor = page.nextCursor();
		}
		while (cursor != null);
		assertThat(ids).as("no row comes twice").hasSize(rows);
		return rows;
	}

	@Test
	void localTimeIsReadInTheConfiguredZone() {
		long finished = this.batch.execution(this.batch.instance("job"), "COMPLETED", START, START.plusMinutes(3));
		long running = this.batch.execution(this.batch.instance("job"), "STARTED", START, null);
		this.batch.node(running, 5, false);

		ExecutionSummary finishedRow = this.queries.findExecution(finished).orElseThrow().summary();
		assertThat(finishedRow.startedAt()).isEqualTo("2026-12-21T12:00:00Z");
		assertThat(finishedRow.endedAt()).isEqualTo("2026-12-21T12:03:00Z");
		assertThat(finishedRow.duration()).isEqualTo(Duration.ofMinutes(3));
		assertThat(finishedRow.node()).isNull();
		ExecutionSummary runningRow = this.queries.findExecution(running).orElseThrow().summary();
		assertThat(runningRow.duration()).isEqualTo(Duration.ofMinutes(10));
		assertThat(runningRow.node().hostName()).isEqualTo("app-2");
		assertThat(runningRow.node().lastHeartbeatAt()).isCloseTo(Instant.now(), within(30, ChronoUnit.SECONDS));
	}

	@Test
	void executionThatIsStillStoppingHasNoEndYet() {
		long id = withNode("STOPPED", 5, false);
		ExecutionSummary row = this.queries.findExecution(id).orElseThrow().summary();
		assertThat(row.endedAt()).isNull();
		assertThat(row.duration()).isEqualTo(Duration.ofMinutes(10));
	}

	@Test
	void endThatSpringBatchCouldNotSaveIsKnownFromTheNode() {
		LocalDateTime now = LocalDateTime.now(ZONE);
		long lost = this.batch.execution(this.batch.instance("job"), "STARTED", now.minusHours(2), null);
		this.batch.node(lost, 5, true);
		long recovered = this.batch.execution(this.batch.instance("job"), "FAILED", now.minusHours(2), now);
		this.batch.node(recovered, 5, true);
		new JdbcTemplate(dataSource()).update("UPDATE ACME.BATCHHARBOR_EXECUTION_NODE SET FINISHED_AT = FINISHED_AT "
				+ "- INTERVAL '3600' SECOND");

		assertThat(this.queries.countStuck()).isEqualTo(1);
		for (long id : List.of(lost, recovered)) {
			ExecutionSummary row = this.queries.findExecution(id).orElseThrow().summary();
			assertThat(row.endedAt()).isCloseTo(Instant.now().minus(1, ChronoUnit.HOURS), within(30, ChronoUnit.SECONDS));
			assertThat(row.duration()).isCloseTo(Duration.ofHours(1), Duration.ofMinutes(1));
		}
	}

	/** Spring Batch writes the time of recover and abandon over the end of the execution. */
	@Test
	void actionDoesNotMakeTheExecutionLonger() {
		LocalDateTime now = LocalDateTime.now(ZONE);
		long recovered = this.batch.execution(this.batch.instance("job"), "FAILED", now.minusHours(2), now);
		this.batch.step(recovered, "settle", "FAILED", "EXECUTING", now.minusHours(2), now);
		this.batch.node(recovered, 3600, false);
		long abandoned = this.batch.execution(this.batch.instance("job"), "ABANDONED", now.minusHours(1), now.plusHours(1));
		this.batch.node(abandoned, 0, true);
		long failed = this.batch.execution(this.batch.instance("job"), "FAILED", now.minusHours(1), now);
		this.batch.node(failed, 5, false);

		ExecutionDetails details = this.queries.findExecution(recovered).orElseThrow();
		assertThat(details.summary().duration()).isCloseTo(Duration.ofHours(1), Duration.ofMinutes(1));
		assertThat(details.steps().get(0).duration()).isEqualTo(details.summary().duration());
		assertThat(this.queries.findExecution(abandoned).orElseThrow().summary().duration())
			.isCloseTo(Duration.ofHours(1), Duration.ofMinutes(1));
		assertThat(this.queries.findExecution(failed).orElseThrow().summary().duration())
			.as("the node was seen a moment ago, END_TIME is right")
			.isEqualTo(Duration.ofHours(1));
	}

	@Test
	void doesNotInventADurationIfTheNodeDiedAtOnce() {
		LocalDateTime now = LocalDateTime.now(ZONE);
		LocalDateTime start = now.minusHours(2);
		long recovered = this.batch.execution(this.batch.instance("job"), "FAILED", start, now);
		this.batch.step(recovered, "check", "COMPLETED", start, start.plusSeconds(3));
		this.batch.step(recovered, "send", "FAILED", start, start.plusSeconds(4));
		this.batch.step(recovered, "settle", "FAILED", "EXECUTING", start.plusSeconds(4), now);
		this.batch.node(recovered, 2 * 3600 + 5, false);

		ExecutionDetails details = this.queries.findExecution(recovered).orElseThrow();
		assertThat(details.summary().duration()).isNull();
		assertThat(details.steps()).extracting(ExecutionDetails.Step::duration)
			.as("recover replaces only the end of the step that was running")
			.containsExactly(Duration.ofSeconds(3), Duration.ofSeconds(4), null);
	}

	/** Old tables in MySQL have no fractions of a second. */
	@Test
	void endMayBeTheSameAsTheStart() {
		long id = this.batch.execution(this.batch.instance("job"), "COMPLETED", START, START);
		this.batch.step(id, "check", "COMPLETED", START, START);

		ExecutionDetails details = this.queries.findExecution(id).orElseThrow();
		assertThat(details.summary().duration()).isZero();
		assertThat(details.steps().get(0).duration()).isZero();
	}

	@Test
	void detailsContainParametersStepsAndAttempts() {
		long instance = this.batch.instance("import");
		long first = this.batch.execution(instance, "FAILED", START, START.plusMinutes(1));
		long second = this.batch.execution(instance, "FAILED", START, START.plusMinutes(1));
		this.batch.parameter(second, "date", "java.time.LocalDate", "2026-12-21", true);
		this.batch.parameter(second, "attemptNote", "java.lang.String", "x", false);
		this.batch.step(second, "load", "COMPLETED", START, START.plusSeconds(41));
		this.batch.step(second, "save", "FAILED", START, null);
		this.batch.node(second, 5, true);

		ExecutionDetails details = this.queries.findExecution(second).orElseThrow();

		assertThat(details.attempts()).extracting(ExecutionSummary::id).containsExactly(second, first);
		assertThat(details.attempt()).isEqualTo(2);
		assertThat(details.attemptCount()).isEqualTo(2);
		assertThat(details.attempts()).extracting(ExecutionSummary::state).containsOnly(ExecutionState.FAILED);
		assertThat(details.failureCause()).isEqualTo("root cause");
		assertThat(details.exitMessage()).isNull();
		assertThat(details.parameters()).containsExactly(
				new ExecutionDetails.Parameter("attemptNote", "java.lang.String", "x", false),
				new ExecutionDetails.Parameter("date", "java.time.LocalDate", "2026-12-21", true));
		assertThat(details.steps()).extracting(ExecutionDetails.Step::name).containsExactly("load", "save");
		ExecutionDetails.Step load = details.steps().get(0);
		assertThat(load.duration()).isEqualTo(Duration.ofSeconds(41));
		assertThat(load.readCount()).isEqualTo(100);
		assertThat(load.writeCount()).isEqualTo(90);
		assertThat(load.filterCount()).isEqualTo(5);
		assertThat(load.skipCount()).isEqualTo(1 + 2 + 3);
		assertThat(load.commitCount()).isEqualTo(7);
		assertThat(load.rollbackCount()).isEqualTo(4);
		assertThat(details.steps().get(1).duration()).isNull();
		assertThat(this.queries.findExecution(-1)).isEmpty();
	}

	@Test
	void restartedExecutionTellsWhichStepsAreDone() {
		long instance = this.batch.instance("import");
		long first = this.batch.execution(instance, "FAILED", START, START.plusMinutes(1));
		this.batch.step(first, "check", "COMPLETED", START, START);
		this.batch.step(first, "report", "COMPLETED", START, START);
		this.batch.step(first, "save", "FAILED", START, START);
		long second = this.batch.execution(instance, "FAILED", START, START.plusMinutes(1));
		this.batch.step(second, "report", "FAILED", START, START);
		long third = this.batch.execution(instance, "STARTED", START, null);
		this.batch.step(third, "save", "STARTED", START, null);

		assertThat(this.queries.findExecution(first).orElseThrow().doneEarlier()).isEmpty();
		assertThat(this.queries.findExecution(third).orElseThrow().doneEarlier())
			.as("report was repeated later and failed")
			.containsExactly(new ExecutionDetails.DoneStep("check", first));
	}

	/** A scheduler may restart a broken job every minute for days. */
	@Test
	void showsOnlyTheNewestAttemptsButCountsAll() {
		long instance = this.batch.instance("import");
		long first = this.batch.execution(instance, "FAILED", START, START.plusMinutes(1));
		this.batch.step(first, "check", "COMPLETED", START, START);
		long second = this.batch.execution(instance, "FAILED", START, START.plusMinutes(1));
		long latest = second;
		for (int i = 0; i < ExecutionQueryRepository.MAX_ATTEMPTS; i++) {
			latest = this.batch.execution(instance, "FAILED", START, START.plusMinutes(1));
		}
		long total = ExecutionQueryRepository.MAX_ATTEMPTS + 2;

		ExecutionDetails newest = this.queries.findExecution(latest).orElseThrow();
		assertThat(newest.attempts()).hasSize(ExecutionQueryRepository.MAX_ATTEMPTS);
		assertThat(newest.attempts().get(0).id()).isEqualTo(latest);
		assertThat(newest.attempt()).isEqualTo(total);
		assertThat(newest.attemptCount()).isEqualTo(total);
		assertThat(newest.doneEarlier()).as("the first attempt is not in the list, but its work counts")
			.containsExactly(new ExecutionDetails.DoneStep("check", first));

		ExecutionDetails old = this.queries.findExecution(second).orElseThrow();
		assertThat(old.attempt()).isEqualTo(2);
		assertThat(old.attemptCount()).isEqualTo(total);
		assertThat(this.queries.findLatestAttempt(instance)).hasValue(latest);
	}

	@Test
	void jobNamesOfDeletedExecutionsAreMissing() {
		long id = this.batch.execution("import", "FAILED");
		assertThat(this.queries.findJobNames(List.of(id, 999_999L))).containsExactly(Map.entry(id, "import"));
		assertThat(this.queries.findJobNames(List.of())).isEmpty();
	}

	@Test
	void instanceWithoutHistoryHasNoAttempts() {
		assertThat(this.queries.findLatestAttempt(999_999)).isEmpty();
	}

	@Test
	void latestExecutionOfEachJob() {
		this.batch.execution("import", "FAILED");
		long latestImport = this.batch.execution("import", "COMPLETED");
		long latestCleanup = this.batch.execution("cleanup", "FAILED");
		assertThat(this.queries.findLatestExecutionOfEachJob()).extracting(ExecutionSummary::id)
			.containsExactly(latestCleanup, latestImport);
	}

	@Test
	void dashboardKeepsOldStuckExecutionsApartFromRecentOnes() {
		LocalDateTime longAgo = START.minusDays(30);
		long oldStuck = this.batch.execution(this.batch.instance("settle"), "STARTED", longAgo, null);
		this.batch.node(oldStuck, 9999, false);
		long failed = this.batch.execution("import", "FAILED");

		Dashboard dashboard = this.queries.findDashboard(START.atZone(ZONE).toInstant().minus(1, ChronoUnit.DAYS));

		assertThat(dashboard.stuck()).extracting(ExecutionSummary::id).containsExactly(oldStuck);
		assertThat(dashboard.recent().items()).extracting(ExecutionSummary::id).containsExactly(failed);
		assertThat(dashboard.jobs()).extracting(ExecutionSummary::jobName).containsExactly("import", "settle");
		assertThat(dashboard.counts()).containsEntry(ExecutionState.STUCK, 1L).containsEntry(ExecutionState.FAILED, 1L);
	}

	@Test
	void dashboardReaderTracksChangesAndRecoversFromDeletes() {
		ExecutionQueryRepository.DashboardReader reader = this.queries.dashboardReader();
		Instant since = START.atZone(ZONE).toInstant().minus(1, ChronoUnit.DAYS);
		JdbcTemplate jdbc = new JdbcTemplate(dataSource());

		long importInstance = this.batch.instance("import");
		long import1 = this.batch.execution(importInstance, "FAILED", START, START.plusMinutes(1));
		long cleanup1 = this.batch.execution("cleanup", "COMPLETED");

		Dashboard initial = reader.read(since);
		assertThat(initial.jobs()).extracting(ExecutionSummary::id).containsExactly(cleanup1, import1);

		Dashboard unchanged = reader.read(since);
		assertThat(unchanged.jobs()).extracting(ExecutionSummary::id).containsExactly(cleanup1, import1);

		long export1 = this.batch.execution(this.batch.instance("export"), "STARTED", START, null);
		this.batch.node(export1, 5, false);
		Dashboard withNewJob = reader.read(since);
		assertThat(withNewJob.jobs()).extracting(ExecutionSummary::id).containsExactly(cleanup1, export1, import1);
		assertThat(withNewJob.jobs().get(1).state()).isEqualTo(ExecutionState.RUNNING);

		long import2 = this.batch.execution(importInstance, "STARTED", START.plusMinutes(2), null);
		this.batch.node(import2, 5, false);
		Dashboard withRestart = reader.read(since);
		assertThat(withRestart.jobs()).extracting(ExecutionSummary::id).containsExactly(cleanup1, export1, import2);
		assertThat(withRestart.jobs().get(2).instanceId()).isEqualTo(importInstance);
		assertThat(withRestart.jobs().get(2).state()).isEqualTo(ExecutionState.RUNNING);

		jdbc.update("UPDATE " + PREFIX + "JOB_EXECUTION SET STATUS = 'COMPLETED', END_TIME = ? WHERE JOB_EXECUTION_ID = ?",
				START.plusMinutes(4), export1);
		jdbc.update("UPDATE ACME.BATCHHARBOR_NODE SET HEARTBEAT_AT = TIMESTAMP '2020-01-01 00:00:00' WHERE NODE_ID = ?",
				"node-" + import2);
		Dashboard transitioned = reader.read(since);
		assertThat(transitioned.jobs().get(1).state()).isEqualTo(ExecutionState.COMPLETED);
		assertThat(transitioned.jobs().get(2).state()).isEqualTo(ExecutionState.STUCK);
		assertThat(transitioned.stuck()).extracting(ExecutionSummary::id).containsExactly(import2);

		jdbc.update("DELETE FROM ACME.BATCHHARBOR_EXECUTION_NODE WHERE JOB_EXECUTION_ID IN (?, ?)", import2, export1);
		jdbc.update("DELETE FROM " + PREFIX + "JOB_EXECUTION WHERE JOB_EXECUTION_ID IN (?, ?)", import2, export1);
		Dashboard afterDelete = reader.read(since);
		assertThat(afterDelete.jobs()).extracting(ExecutionSummary::id).containsExactly(cleanup1, import1);
	}

	@Test
	void dashboardReaderHandlesEmptyDatabaseAndResyncsAfterInterval() {
		AtomicReference<Instant> now = new AtomicReference<>(NOW);
		ExecutionQueryRepository.DashboardReader reader = reader(dataSource(), now);
		Instant since = START.atZone(ZONE).toInstant().minus(1, ChronoUnit.DAYS);
		JdbcTemplate jdbc = new JdbcTemplate(dataSource());

		assertThat(reader.read(since).jobs()).isEmpty();
		assertThat(reader.read(since).jobs()).isEmpty();

		long first = this.batch.execution("import", "COMPLETED");
		assertThat(reader.read(since).jobs()).extracting(ExecutionSummary::id).containsExactly(first);

		long betaInstance = this.batch.instance("beta");
		jdbc.update("INSERT INTO " + PREFIX + "JOB_EXECUTION (JOB_EXECUTION_ID, VERSION, JOB_INSTANCE_ID, "
				+ "CREATE_TIME, START_TIME, END_TIME, STATUS, EXIT_CODE, EXIT_MESSAGE) VALUES (?, 0, ?, ?, ?, ?, 'COMPLETED', 'COMPLETED', '')",
				105_000L, betaInstance, START, START, START.plusMinutes(1));
		assertThat(reader.read(since).jobs()).extracting(ExecutionSummary::id).containsExactly(105_000L, first);

		long alphaInstance = this.batch.instance("alpha");
		jdbc.update("INSERT INTO " + PREFIX + "JOB_EXECUTION (JOB_EXECUTION_ID, VERSION, JOB_INSTANCE_ID, "
				+ "CREATE_TIME, START_TIME, END_TIME, STATUS, EXIT_CODE, EXIT_MESSAGE) VALUES (?, 0, ?, ?, ?, ?, 'COMPLETED', 'COMPLETED', '')",
				100_000L, alphaInstance, START, START, START.plusMinutes(1));
		assertThat(reader.read(since).jobs()).extracting(ExecutionSummary::id).containsExactly(105_000L, first);

		now.set(NOW.plus(Duration.ofMinutes(5)));
		assertThat(reader.read(since).jobs()).extracting(ExecutionSummary::id)
			.containsExactly(100_000L, 105_000L, first);
	}

	/** On a very long history or a slow disk. The page used to stay empty and the scan started again at once. */
	@Test
	void dashboardWorksWhenTheFullScanTakesTooLong() {
		execution(1, "retired");
		execution(500_000, "import");
		AtomicReference<Instant> now = new AtomicReference<>(NOW);
		SlowQuery slow = SlowQuery.fullScan(dataSource());
		ExecutionQueryRepository.DashboardReader reader = reader(slow, now);
		Instant since = START.atZone(ZONE).toInstant().minus(1, ChronoUnit.DAYS);

		Dashboard first = reader.read(since);
		assertThat(first.jobs()).extracting(ExecutionSummary::jobName).containsExactly("import");
		assertThat(first.counts()).containsEntry(ExecutionState.COMPLETED, 2L);
		assertThat(reader.read(since).jobs()).hasSize(1);
		assertThat(slow.runs).as("not repeated at once").hasValue(1);

		slow.enabled = false;
		now.set(now.get().plus(Duration.ofMinutes(5)));
		assertThat(reader.read(since).jobs()).extracting(ExecutionSummary::jobName).containsExactly("import", "retired");

		// A long time without an open console.
		execution(700_000, "retired");
		execution(1_000_000, "import");
		slow.enabled = true;
		now.set(now.get().plus(Duration.ofMinutes(5)));
		assertThat(reader.read(since).jobs()).extracting(ExecutionSummary::id).containsExactly(1_000_000L, 700_000L);
		deleteExecution(700_000);
		assertThat(reader.read(since).jobs()).extracting(ExecutionSummary::jobName).containsExactly("import");
		assertThat(reader.read(since).jobs()).hasSize(1);
		assertThat(slow.runs).as("one per interval and one after the deletion").hasValue(4);
	}

	/** The next read used to search the whole history, and here that is too slow. */
	@Test
	void dashboardReadsOnlyNewIdsAfterTheNewestExecutionIsDeleted() {
		execution(1, "retired");
		execution(500_000, "import");
		ExecutionQueryRepository.DashboardReader reader = reader(SlowQuery.fullScan(dataSource()),
				new AtomicReference<>(NOW));
		Instant since = START.atZone(ZONE).toInstant().minus(1, ChronoUnit.DAYS);

		assertThat(reader.read(since).jobs()).extracting(ExecutionSummary::jobName).containsExactly("import");
		deleteExecution(500_000);
		assertThat(reader.read(since).jobs()).isEmpty();
		assertThat(reader.read(since).jobs()).as("the old job is found by the next full scan").isEmpty();
	}

	/** The old jobs used to disappear for 5 minutes, and the slow counts were read twice in a row. */
	@Test
	void slowCountsDoNotShortenTheListOfJobs() {
		execution(1, "retired");
		execution(500_000, "import");
		SlowQuery scan = SlowQuery.fullScan(dataSource());
		scan.enabled = false;
		SlowQuery counts = new SlowQuery(scan, "AND (e.STATUS IS NULL", "AND ");
		ExecutionQueryRepository.DashboardReader reader = reader(counts, new AtomicReference<>(NOW));
		Instant since = START.atZone(ZONE).toInstant().minus(1, ChronoUnit.DAYS);

		assertThatExceptionOfType(QueryTimeoutException.class).isThrownBy(() -> reader.read(since));
		assertThat(counts.runs).hasValue(1);

		counts.enabled = false;
		assertThat(reader.read(since).jobs()).extracting(ExecutionSummary::jobName).containsExactly("import", "retired");
		assertThat(scan.runs).as("the found jobs are not lost").hasValue(1);
	}

	private void execution(long id, String jobName) {
		long created = this.batch.execution(jobName, "COMPLETED");
		new JdbcTemplate(dataSource()).update("UPDATE " + PREFIX + "JOB_EXECUTION SET JOB_EXECUTION_ID = ? "
				+ "WHERE JOB_EXECUTION_ID = ?", id, created);
	}

	private void deleteExecution(long id) {
		new JdbcTemplate(dataSource())
			.update("DELETE FROM " + PREFIX + "JOB_EXECUTION WHERE JOB_EXECUTION_ID = ?", id);
	}

	private static ExecutionQueryRepository.DashboardReader reader(DataSource dataSource, AtomicReference<Instant> now) {
		Clock clock = new Clock() {
			@Override
			public ZoneId getZone() {
				return ZoneOffset.UTC;
			}

			@Override
			public Clock withZone(ZoneId zone) {
				return this;
			}

			@Override
			public Instant instant() {
				return now.get();
			}
		};
		return new ExecutionQueryRepository(dataSource, DatabaseDialect.detect(dataSource), new BatchTables(PREFIX),
				OWN_TABLES, ZONE, HEARTBEAT, clock)
			.dashboardReader();
	}

	/** Makes one query sleep until the database cancels it after a second. */
	private static final class SlowQuery extends DelegatingDataSource {

		private final AtomicInteger runs = new AtomicInteger();

		private final String marker;

		private final String slow;

		private volatile boolean enabled = true;

		/**
		 * @param marker the part of the query before which it sleeps
		 * @param condition the beginning of the condition that sleeps
		 */
		private SlowQuery(DataSource dataSource, String marker, String condition) {
			super(dataSource);
			this.marker = marker;
			this.slow = condition + ((DatabaseDialect.detect(dataSource) == DatabaseDialect.MYSQL) ? "SLEEP(30) = 0 "
					: "pg_sleep(30) IS NOT NULL ") + marker;
		}

		private static SlowQuery fullScan(DataSource dataSource) {
			return new SlowQuery(dataSource, "GROUP BY li.JOB_NAME", "WHERE ");
		}

		@Override
		public Connection getConnection() throws SQLException {
			Connection real = super.getConnection();
			Connection connection = mock(Connection.class, delegatesTo(real));
			doAnswer((call) -> {
				String sql = call.getArgument(0);
				if (!sql.contains(this.marker)) {
					return real.prepareStatement(sql);
				}
				this.runs.incrementAndGet();
				if (!this.enabled) {
					return real.prepareStatement(sql);
				}
				PreparedStatement statement = real.prepareStatement(sql.replace(this.marker, this.slow));
				PreparedStatement impatient = mock(PreparedStatement.class, delegatesTo(statement));
				doAnswer((timeout) -> {
					statement.setQueryTimeout(1);
					return null;
				}).when(impatient).setQueryTimeout(anyInt());
				return impatient;
			}).when(connection).prepareStatement(anyString());
			return connection;
		}

	}

	/** Otherwise the counts would contradict the list below them. */
	@Test
	void dashboardShowsOneMoment() throws Exception {
		Instant since = START.atZone(ZONE).toInstant().minus(1, ChronoUnit.DAYS);
		Thread writer = new Thread(() -> {
			for (int i = 0; i < 150; i++) {
				this.batch.execution("cleanup", "COMPLETED");
			}
		});
		writer.start();
		try {
			do {
				Dashboard dashboard = this.queries.findDashboard(since);
				assertThat(dashboard.counts().get(ExecutionState.COMPLETED)).isEqualTo(dashboard.recent().items().size());
			}
			while (writer.isAlive());
		}
		finally {
			writer.join();
		}
	}

	@Test
	void countsKeepOldUnfinishedExecutions() {
		LocalDateTime longAgo = START.minusDays(30);
		this.batch.execution(this.batch.instance("job"), "FAILED", longAgo, longAgo);
		long oldStuck = this.batch.execution(this.batch.instance("job"), "STARTED", longAgo, null);
		this.batch.node(oldStuck, 9999, false);
		this.batch.execution("job", "FAILED");
		this.batch.execution("job", "COMPLETED");
		this.batch.execution("job", "COMPLETED");

		Map<ExecutionState, Long> counts = this.queries
			.countByState(START.atZone(ZONE).toInstant().minus(1, ChronoUnit.DAYS));

		assertThat(counts).containsOnlyKeys(ExecutionState.values())
			.containsEntry(ExecutionState.STUCK, 1L)
			.containsEntry(ExecutionState.FAILED, 1L)
			.containsEntry(ExecutionState.COMPLETED, 2L)
			.containsEntry(ExecutionState.RUNNING, 0L);
		assertThat(this.queries.countStuck()).isEqualTo(1L);
	}

	@Test
	void onlyJobsOfSilentNodesAreStuck() {
		assertThat(this.queries.countStuck()).isZero();
		withNode("STARTED", 5, false);
		withNode("STOPPED", 120, false);
		this.batch.execution("job", "STARTED");
		assertThat(this.queries.countStuck()).isZero();
		withNode("STARTING", 120, false);
		assertThat(this.queries.countStuck()).isEqualTo(1L);
	}

	@Test
	void lastStepUpdateIgnoresFailedSteps() {
		long id = this.batch.execution("job", "STARTED");
		assertThat(this.queries.findLastStepUpdate(id)).isEmpty();
		this.batch.step(id, "load", "COMPLETED", START, START);
		assertThat(this.queries.findLastStepUpdate(id)).isEmpty();
		this.batch.step(id, "send:p1", "STARTED", START, null);
		this.batch.step(id, "send:p2", "FAILED", START, START);
		JdbcTemplate jdbc = new JdbcTemplate(dataSource());
		jdbc.update("UPDATE ACME.BATCH_STEP_EXECUTION SET LAST_UPDATED = ? WHERE STEP_NAME = 'load'", START);
		jdbc.update("UPDATE ACME.BATCH_STEP_EXECUTION SET LAST_UPDATED = ? WHERE STEP_NAME = 'send:p1'",
				START.plusMinutes(1));
		jdbc.update("UPDATE ACME.BATCH_STEP_EXECUTION SET LAST_UPDATED = ? WHERE STEP_NAME = 'send:p2'",
				START.plusMinutes(2));

		assertThat(this.queries.findLastStepUpdate(id)).hasValue(START.plusMinutes(1).atZone(ZONE).toInstant());
	}

	/** Here because it needs the same tables with a prefix on both databases. */
	@Test
	void cleanupDeletesOnlyWhatNobodyCanSee() {
		int old = 31 * 24 * 3600;
		long kept = this.batch.execution("job", "COMPLETED");
		this.batch.node(kept, old, true);
		long stuck = this.batch.execution("job", "STARTED");
		this.batch.node(stuck, old, false);
		long deletedLongAgo = 1_000_001;
		this.batch.node(deletedLongAgo, old, false);
		long deletedRecently = 1_000_002;
		this.batch.node(deletedRecently, 3600, true);
		long locked = 1_000_003;
		this.batch.node(locked, old, true);
		JdbcTemplate jdbc = new JdbcTemplate(dataSource());
		jdbc.update("INSERT INTO ACME.BATCHHARBOR_AUDIT (ACTION_KEY, JOB_EXECUTION_ID, ACTIVE_EXECUTION_ID, ACTION_TYPE, STATUS, "
				+ "USER_NAME, NODE_ID, REQUESTED_AT) VALUES ('k', 1, 1, 'STOP', 'IN_PROGRESS', 'u', ?, CURRENT_TIMESTAMP)",
				"node-" + locked);

		try {
			new NodeCleanup(dataSource(), DatabaseDialect.detect(dataSource()), new BatchTables(PREFIX),
					OWN_TABLES, Duration.ofDays(30))
				.clean();
		}
		finally {
			jdbc.update("DELETE FROM ACME.BATCHHARBOR_AUDIT");
		}

		assertThat(jdbc.queryForList("SELECT JOB_EXECUTION_ID FROM ACME.BATCHHARBOR_EXECUTION_NODE", Long.class))
			.containsExactlyInAnyOrder(kept, stuck, deletedRecently);
		assertThat(jdbc.queryForList("SELECT NODE_ID FROM ACME.BATCHHARBOR_NODE", String.class))
			.containsExactlyInAnyOrder("node-" + kept, "node-" + stuck, "node-" + deletedRecently, "node-" + locked);
		assertThat(this.queries.findExecution(stuck).orElseThrow().summary().state()).isEqualTo(ExecutionState.STUCK);
	}

	@Test
	void cleanupHandlesMoreRowsThanOneStatement() {
		JdbcTemplate jdbc = new JdbcTemplate(dataSource());
		List<Object[]> rows = new ArrayList<>();
		for (long id = 1; id <= 2500; id++) {
			rows.add(new Object[] { 2_000_000 + id, "gone" });
		}
		jdbc.batchUpdate("INSERT INTO ACME.BATCHHARBOR_EXECUTION_NODE (JOB_EXECUTION_ID, NODE_ID, FINISHED_AT) "
				+ "VALUES (?, ?, TIMESTAMP '2020-01-01 00:00:00')", rows);
		this.batch.node(1_999_999, 5, true);
		this.batch.node(2_002_600, 5, true);

		new NodeCleanup(dataSource(), DatabaseDialect.detect(dataSource()), new BatchTables(PREFIX),
				OWN_TABLES, Duration.ofDays(30))
			.clean();

		assertThat(jdbc.queryForList("SELECT JOB_EXECUTION_ID FROM ACME.BATCHHARBOR_EXECUTION_NODE", Long.class))
			.containsExactlyInAnyOrder(1_999_999L, 2_002_600L);
	}

	/** The search and the deletion are two transactions, and a sleeping laptop may wake up between them. */
	@Test
	void cleanupKeepsANodeThatGetsAJobAtTheLastMoment() {
		this.batch.node(1_000_001, 31 * 24 * 3600, true);
		JdbcTemplate jdbc = new JdbcTemplate(dataSource());
		jdbc.update("DELETE FROM ACME.BATCHHARBOR_EXECUTION_NODE");
		AtomicInteger connections = new AtomicInteger();
		DataSource late = new DelegatingDataSource(dataSource()) {
			@Override
			public Connection getConnection() throws SQLException {
				// Two searches come before the first deletion.
				if (connections.incrementAndGet() == 3) {
					jdbc.update("INSERT INTO ACME.BATCHHARBOR_EXECUTION_NODE (JOB_EXECUTION_ID, NODE_ID) "
							+ "VALUES (1, 'node-1000001')");
				}
				return super.getConnection();
			}
		};

		new NodeCleanup(late, DatabaseDialect.detect(dataSource()), new BatchTables(PREFIX), OWN_TABLES, Duration.ofDays(30))
			.clean();

		assertThat(connections).as("the node was found and a deletion was tried").hasValue(3);
		assertThat(jdbc.queryForList("SELECT NODE_ID FROM ACME.BATCHHARBOR_NODE", String.class))
			.containsExactly("node-1000001");
	}

}
