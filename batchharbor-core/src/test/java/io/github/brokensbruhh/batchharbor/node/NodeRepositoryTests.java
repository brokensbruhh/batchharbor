package io.github.brokensbruhh.batchharbor.node;

import java.io.IOException;
import java.time.Duration;
import java.util.List;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.willDoNothing;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.atLeast;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NodeRepositoryTests {

	private EmbeddedPostgres postgres;

	private JdbcTemplate jdbc;

	private NodeRepository repository;

	@BeforeAll
	void startPostgres() throws IOException {
		this.postgres = EmbeddedPostgres.start();
		DataSource dataSource = this.postgres.getPostgresDatabase();
		DatabasePopulatorUtils.execute(
				new ResourceDatabasePopulator(new ClassPathResource(DatabaseDialect.POSTGRESQL.schemaLocation())),
				dataSource);
		this.jdbc = new JdbcTemplate(dataSource);
		this.repository = new NodeRepository(dataSource, DatabaseDialect.POSTGRESQL,
				BatchHarborTables.nextTo("BATCH_"));
	}

	@AfterAll
	void stopPostgres() throws IOException {
		if (this.postgres != null) {
			this.postgres.close();
		}
	}

	@BeforeEach
	void clear() {
		this.jdbc.update("DELETE FROM BATCHHARBOR_NODE");
	}

	@Test
	void countsOnlyLiveNodes() {
		assertThat(this.repository.countLiveNodes(Duration.ofSeconds(60))).isZero();

		this.repository.heartbeat("node-1", "host-1");
		this.repository.heartbeat("node-2", "host-2");
		this.jdbc.update("INSERT INTO BATCHHARBOR_NODE (NODE_ID, HOST_NAME, STARTED_AT, HEARTBEAT_AT) "
				+ "VALUES ('node-old', 'host-old', TIMESTAMP '2020-01-01 00:00:00', TIMESTAMP '2020-01-01 00:00:00')");

		assertThat(this.repository.countLiveNodes(Duration.ofSeconds(60))).isEqualTo(2L);
	}

	@Test
	void heartbeatTracksLastBeatAndErrors() {
		NodeHeartbeat ok = new NodeHeartbeat(this.repository, Duration.ofSeconds(30), Duration.ofSeconds(60));
		try {
			ok.start();
			assertThat(ok.lastBeatAt()).isNotNull();
			assertThat(ok.lastError()).isNull();
		}
		finally {
			ok.stop();
		}

		NodeRepository broken = mock(NodeRepository.class);
		willThrow(new IllegalStateException("connection refused")).given(broken).heartbeat(anyString(), anyString());
		NodeHeartbeat failing = new NodeHeartbeat(broken, Duration.ofSeconds(30), Duration.ofSeconds(60));
		try {
			failing.start();
			assertThat(failing.lastBeatAt()).isNull();
			assertThat(failing.lastError()).isEqualTo("connection refused");
		}
		finally {
			failing.stop();
		}
	}

	@Test
	void heartbeatContinuesAfterAnError() {
		NodeRepository repository = mock(NodeRepository.class);
		willDoNothing().willThrow(new OutOfMemoryError("Java heap space"))
			.willDoNothing()
			.given(repository)
			.heartbeat(anyString(), anyString());
		NodeHeartbeat heartbeat = new NodeHeartbeat(repository, Duration.ofMillis(20), Duration.ofSeconds(1));
		try {
			heartbeat.start();
			await().atMost(Duration.ofSeconds(5))
				.untilAsserted(() -> verify(repository, atLeast(4)).heartbeat(anyString(), anyString()));
			assertThat(heartbeat.lastError()).isNull();
		}
		finally {
			heartbeat.stop();
		}
	}

	@Test
	void recordsTheEndWhenTheDatabaseRejectsTheFailureCause() {
		this.jdbc.execute("CREATE DATABASE latin ENCODING 'LATIN1' LC_COLLATE 'C' LC_CTYPE 'C' TEMPLATE template0");
		DataSource latin = this.postgres.getDatabase("postgres", "latin");
		DatabasePopulatorUtils.execute(
				new ResourceDatabasePopulator(new ClassPathResource(DatabaseDialect.POSTGRESQL.schemaLocation())), latin);
		NodeRepository nodes = new NodeRepository(latin, DatabaseDialect.POSTGRESQL,
				BatchHarborTables.nextTo("BATCH_"));

		runAndFail(nodes, 1L, "\u0444\u0430\u0439\u043b \u043d\u0435 \u043d\u0430\u0439\u0434\u0435\u043d");
		runAndFail(nodes, 2L, "file not found");

		assertThat(nodes.isFinished(1L)).isTrue();
		assertThat(nodes.findFailureCause(1L)).isEmpty();
		assertThat(nodes.isFinished(2L)).isTrue();
		assertThat(nodes.findFailureCause(2L)).hasValue("IllegalStateException: file not found");
	}

	@Test
	void recordsAFailureCauseWithNulCharacters() {
		runAndFail(this.repository, 3L, "input=[a\u0000b\u0000]");

		assertThat(this.repository.isFinished(3L)).isTrue();
		assertThat(this.repository.findFailureCause(3L)).hasValue("IllegalStateException: input=[ab]");
	}

	/** The Spring Batch tables may be created anew, and their ids start from 1 again. */
	@Test
	void newExecutionReplacesAnOldOneWithTheSameId() {
		this.repository.heartbeat("old-node", "app-1");
		this.repository.heartbeat("new-node", "app-2");
		this.repository.bind(4L, "old-node");
		this.repository.markFinished(4L, "old cause", Duration.ZERO);

		this.repository.bind(4L, "new-node");

		assertThat(this.repository.findNodeId(4L)).hasValue("new-node");
		assertThat(this.repository.isFinished(4L)).isFalse();
		assertThat(this.repository.findFailureCause(4L)).isEmpty();
	}

	/** Spring Batch could not save that the job started, so it did not call beforeJob. */
	@Test
	void recordsTheEndOfAJobThatCouldNotStart() {
		JobExecution execution = new JobExecution(5L, new JobInstance(5L, "job"), new JobParameters());
		execution.setStatus(BatchStatus.FAILED);
		execution.addFailureException(new IllegalStateException("connection refused"));

		listener(this.repository).afterJob(execution);

		assertThat(this.repository.findNodeId(5L)).isPresent();
		assertThat(this.repository.isFinished(5L)).isTrue();
		assertThat(this.repository.findFailureCause(5L)).hasValue("IllegalStateException: connection refused");
	}

	private static NodeTrackingListener listener(NodeRepository nodes) {
		return new NodeTrackingListener(nodes, new NodeHeartbeat(nodes, Duration.ofSeconds(30), Duration.ofSeconds(60)), new JobStarts(),
				new SecretMasker(List.of()));
	}

	private static void runAndFail(NodeRepository nodes, long id, String message) {
		JobExecution execution = new JobExecution(id, new JobInstance(id, "job"), new JobParameters());
		NodeTrackingListener listener = listener(nodes);
		listener.beforeJob(execution);
		execution.setStatus(BatchStatus.FAILED);
		execution.addFailureException(new IllegalStateException(message));
		listener.afterJob(execution);
	}

}
