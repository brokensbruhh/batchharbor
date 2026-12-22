package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import com.zaxxer.hikari.HikariDataSource;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;

import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;

class SchemaInitializerTests {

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
						SchemaInitializer.createTables(dataSource, DatabaseDialect.POSTGRESQL);
					}, (task) -> new Thread(task).start()));
				}
				CompletableFuture.allOf(all.toArray(CompletableFuture[]::new)).get(30, TimeUnit.SECONDS);
				assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM BATCHHARBOR_AUDIT", Integer.class)).isZero();
			}
		}
	}

}
