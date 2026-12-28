package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.boot.LazyInitializationBeanFactoryPostProcessor;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

class SchemaInitializerTests {

	private static final BatchHarborTables TABLES = BatchHarborTables.nextTo("BATCH_");

	@Test
	void manyNodesCreateTheTablesAtTheSameMoment() throws Exception {
		int nodes = 6;
		try (EmbeddedPostgres postgres = EmbeddedPostgres.start(); HikariDataSource dataSource = new HikariDataSource()) {
			// Ready connections, like in a real application: opening them would hide the race.
			dataSource.setDataSource(postgres.getPostgresDatabase());
			dataSource.setMaximumPoolSize(nodes);
			JdbcTemplate jdbc = new JdbcTemplate(dataSource);
			for (int round = 0; round < 100; round++) {
				jdbc.execute("DROP TABLE IF EXISTS BATCHHARBOR_NODE, BATCHHARBOR_EXECUTION_NODE, BATCHHARBOR_AUDIT");
				CyclicBarrier start = new CyclicBarrier(nodes);
				List<CompletableFuture<Void>> all = new ArrayList<>();
				for (int node = 0; node < nodes; node++) {
					all.add(CompletableFuture.runAsync(() -> {
						try {
							start.await(10, TimeUnit.SECONDS);
						}
						catch (Exception ex) {
							throw new IllegalStateException(ex);
						}
						new SchemaInitializer(dataSource, DatabaseDialect.POSTGRESQL, TABLES).createTables();
					}, (task) -> new Thread(task).start()));
				}
				CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
				assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM BATCHHARBOR_AUDIT", Integer.class)).isZero();
			}
		}
	}

	@ParameterizedTest
	@ValueSource(booleans = { false, true })
	void applicationWithItsOwnRepositoryGetsTheTablesToo(boolean lazy) throws Exception {
		try (EmbeddedPostgres postgres = EmbeddedPostgres.start()) {
			DataSource dataSource = postgres.getPostgresDatabase();
			ApplicationContextRunner runner = application(dataSource)
				.withPropertyValues("batchharbor.schema.initialize=true")
				.withBean(NodeRepository.class, () -> new NodeRepository(dataSource, DatabaseDialect.POSTGRESQL, TABLES));
			if (lazy) {
				runner = runner.withInitializer((context) -> context
					.addBeanFactoryPostProcessor(new LazyInitializationBeanFactoryPostProcessor()));
			}
			runner.run((context) -> assertThat(context.getBean(NodeHeartbeat.class).lastBeatAt()).isNotNull());
		}
	}

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void tellsOnceAboutTheTablesOfAnOlderVersion(CapturedOutput log) throws Exception {
		try (EmbeddedPostgres postgres = EmbeddedPostgres.start()) {
			ApplicationContextRunner application = application(postgres.getPostgresDatabase())
				.withPropertyValues("batchharbor.schema.initialize=true");
			application.run((context) -> assertThat(context).hasNotFailed());
			assertThat(log).doesNotContain("table-prefix");

			ApplicationContextRunner orders = application.withPropertyValues("spring.batch.jdbc.table-prefix=ORDERS_");
			orders.run((context) -> assertThat(context).hasNotFailed());
			orders.run((context) -> assertThat(context).hasNotFailed());
			assertThat(log).containsOnlyOnce("BatchHarbor creates ORDERS_BATCHHARBOR_NODE")
				.contains("batchharbor.schema.table-prefix=BATCHHARBOR_");
		}
	}

	@Test
	@ExtendWith(OutputCaptureExtension.class)
	void theLogSaysHowToCreateMissingTables(CapturedOutput log) throws Exception {
		try (EmbeddedPostgres postgres = EmbeddedPostgres.start()) {
			application(postgres.getPostgresDatabase()).run((context) -> {
				assertThat(context).hasNotFailed();
				assertThat(log).containsPattern("heartbeat failed: .*batchharbor_node.*If BatchHarbor has no tables yet,"
						+ " set batchharbor.schema.initialize=true or run the script from the README");
			});
		}
	}

	private static ApplicationContextRunner application(DataSource dataSource) {
		return new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(BatchHarborAutoConfiguration.class))
			.withBean(DataSource.class, () -> dataSource)
			.withBean(JobRepository.class, () -> mock(JobRepository.class))
			.withBean(JobOperator.class, () -> mock(JobOperator.class));
	}

}
