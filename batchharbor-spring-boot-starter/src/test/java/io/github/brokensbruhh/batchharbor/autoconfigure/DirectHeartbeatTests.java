package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeLiveness;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.extension.ExtendWith;

import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.datasource.lookup.AbstractRoutingDataSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/** The tables are in a schema of their own, so a connection without the settings of the pool fails. */
@ExtendWith(OutputCaptureExtension.class)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DirectHeartbeatTests {

	private static final BatchHarborTables TABLES = BatchHarborTables.nextTo("BATCH_");

	private static final Duration MINUTE = Duration.ofMinutes(1);

	private static final Duration SECOND = Duration.ofSeconds(1);

	private EmbeddedPostgres postgres;

	private JdbcTemplate admin;

	private NodeRepository nodes;

	private HikariDataSource pool;

	@BeforeAll
	void createTables() throws Exception {
		this.postgres = EmbeddedPostgres.start();
		this.admin = new JdbcTemplate(this.postgres.getPostgresDatabase());
		this.admin.execute("CREATE SCHEMA batch");
		DataSource inSchema = this.postgres.getPostgresDatabase(Map.of("currentSchema", "batch"));
		new ResourceDatabasePopulator(new ClassPathResource(DatabaseDialect.POSTGRESQL.schemaLocation()))
			.execute(inSchema);
		this.nodes = new NodeRepository(inSchema, DatabaseDialect.POSTGRESQL, TABLES);
	}

	@AfterAll
	void stopPostgres() throws IOException {
		this.postgres.close();
	}

	@BeforeEach
	void createPool() {
		this.pool = new HikariDataSource();
		this.pool.setSchema("batch");
		this.pool.setMaximumPoolSize(1);
		this.pool.setConnectionTimeout(300);
		this.pool.addDataSourceProperty("ApplicationName", "billing");
	}

	@AfterEach
	void closePool() {
		this.pool.close();
	}

	private void useUrl() {
		this.pool.setJdbcUrl(this.postgres.getJdbcUrl("postgres", "postgres"));
	}

	private NodeLiveness beatWhileThePoolIsBusy(UnaryOperator<DataSource> wrapper) throws SQLException {
		DataSource dataSource = wrapper.apply(this.pool);
		NodeHeartbeat heartbeat = new NodeHeartbeat(new NodeRepository(dataSource, DatabaseDialect.POSTGRESQL, TABLES),
				MINUTE, MINUTE.multipliedBy(2), new DirectHeartbeat(dataSource, DatabaseDialect.POSTGRESQL, TABLES, SECOND));
		try (Connection busy = this.pool.getConnection()) {
			assertThat(busy.isClosed()).isFalse();
			heartbeat.start();
			assertThat(heartbeat.lastError()).isNull();
			assertThat(this.admin.queryForObject(
					"SELECT COUNT(*) FROM pg_stat_activity WHERE application_name = 'billing'", Integer.class))
				.as("only the busy connection is left")
				.isEqualTo(1);
		}
		finally {
			heartbeat.stop();
		}
		return this.nodes.nodeLiveness(heartbeat.nodeId(), MINUTE);
	}

	@Test
	void keepsTheSettingsOfThePool() throws Exception {
		useUrl();
		assertThat(beatWhileThePoolIsBusy((it) -> it)).isEqualTo(NodeLiveness.ALIVE);
	}

	@Test
	void worksWithoutAnUrl() throws Exception {
		this.pool.setDataSourceClassName("org.postgresql.ds.PGSimpleDataSource");
		this.pool.addDataSourceProperty("url", this.postgres.getJdbcUrl("postgres", "postgres"));
		assertThat(beatWhileThePoolIsBusy((it) -> it)).isEqualTo(NodeLiveness.ALIVE);
	}

	@Test
	void findsThePoolBehindAWrapperOrARoutingDataSource() throws Exception {
		useUrl();
		assertThat(beatWhileThePoolIsBusy(DelegatingDataSource::new)).isEqualTo(NodeLiveness.ALIVE);
		assertThat(beatWhileThePoolIsBusy((it) -> {
			AbstractRoutingDataSource routing = new AbstractRoutingDataSource() {
				@Override
				protected Object determineCurrentLookupKey() {
					return "main";
				}
			};
			routing.setTargetDataSources(Map.of("main", it));
			routing.afterPropertiesSet();
			return routing;
		})).isEqualTo(NodeLiveness.ALIVE);
	}

	/** A far database may need more time to open a connection than the pool waits for one. */
	@Test
	void opensOneConnectionEvenIfItTakesLong() throws Exception {
		useUrl();
		this.admin.execute("CREATE TABLE batch.opened (id SERIAL)");
		this.pool.setConnectionInitSql("INSERT INTO batch.opened DEFAULT VALUES; SELECT pg_sleep(0.5)");
		assertThat(beatWhileThePoolIsBusy((it) -> it)).isEqualTo(NodeLiveness.ALIVE);
		assertThat(this.admin.queryForObject("SELECT COUNT(*) FROM batch.opened", Integer.class))
			.as("the busy connection and one more")
			.isEqualTo(2);
	}

	@Test
	void doesNotWarnAboutTheIdleTimeoutOfThePool(CapturedOutput output) throws Exception {
		useUrl();
		this.pool.setIdleTimeout(MINUTE.toMillis());
		this.pool.setMaxLifetime(MINUTE.toMillis());
		assertThat(beatWhileThePoolIsBusy((it) -> it)).isEqualTo(NodeLiveness.ALIVE);
		assertThat(output).contains("batchharbor-heartbeat - Start")
			.doesNotContain("batchharbor-heartbeat - idleTimeout");
	}

	@Test
	void doesNotAddItselfToTheMetricsOfThePool() throws Exception {
		useUrl();
		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		this.pool.setMetricRegistry(registry);
		assertThat(beatWhileThePoolIsBusy((it) -> it)).isEqualTo(NodeLiveness.ALIVE);
		assertThat(registry.find("hikaricp.connections.max").gauges()).hasSize(1);
	}

	@Test
	void doesNothingWithoutHikari() {
		for (DataSource other : List.of(this.postgres.getPostgresDatabase(), mock(DataSource.class))) {
			assertThat(new DirectHeartbeat(other, DatabaseDialect.POSTGRESQL, TABLES, SECOND).heartbeat("node", "host"))
				.isFalse();
		}
	}

	@Test
	void warnsWhenThePoolWaitsTooLong(CapturedOutput output) {
		useUrl();
		DirectHeartbeat fallback = new DirectHeartbeat(this.pool, DatabaseDialect.POSTGRESQL, TABLES, SECOND);
		this.pool.setConnectionTimeout(30_000);

		fallback.checkTimeouts(Duration.ofSeconds(10), Duration.ofSeconds(60));
		assertThat(output).doesNotContain("may look dead");

		fallback.checkTimeouts(Duration.ofSeconds(10), Duration.ofSeconds(40));
		assertThat(output).contains("may look dead");
	}

}
