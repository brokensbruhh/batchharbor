package io.github.brokensbruhh.batchharbor.node;

import java.io.IOException;
import java.time.Duration;

import javax.sql.DataSource;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;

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
		this.repository = new NodeRepository(dataSource, DatabaseDialect.POSTGRESQL);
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
		NodeHeartbeat ok = new NodeHeartbeat(this.repository, Duration.ofSeconds(30));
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
		NodeHeartbeat failing = new NodeHeartbeat(broken, Duration.ofSeconds(30));
		try {
			failing.start();
			assertThat(failing.lastBeatAt()).isNull();
			assertThat(failing.lastError()).isEqualTo("connection refused");
		}
		finally {
			failing.stop();
		}
	}

}
