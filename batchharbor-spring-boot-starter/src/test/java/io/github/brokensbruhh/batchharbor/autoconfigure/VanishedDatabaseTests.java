package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.io.IOException;
import java.io.InputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.sql.Connection;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.batch.autoconfigure.BatchAutoConfiguration;
import org.springframework.boot.batch.jdbc.autoconfigure.BatchJdbcAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * The host of the database disappears and another one takes its address. The old connections stay
 * open, but no answer comes.
 */
class VanishedDatabaseTests {

	private EmbeddedPostgres postgres;

	private JdbcTemplate jdbc;

	private Network network;

	private HikariDataSource pool;

	@BeforeEach
	void start() throws IOException {
		this.postgres = EmbeddedPostgres.start();
		DataSource database = this.postgres.getPostgresDatabase();
		new ResourceDatabasePopulator(new ClassPathResource("org/springframework/batch/core/schema-postgresql.sql"))
			.execute(database);
		this.jdbc = new JdbcTemplate(database);
		this.network = new Network(this.postgres.getPort());
		this.pool = new HikariDataSource();
		this.pool.setJdbcUrl("jdbc:postgresql://localhost:" + this.network.port() + "/postgres?user=postgres");
		this.pool.setMaximumPoolSize(3);
		this.pool.setConnectionTimeout(500);
		this.pool.setValidationTimeout(250);
	}

	@AfterEach
	void stop() throws IOException {
		this.pool.close();
		this.network.close();
		this.postgres.close();
	}

	@Test
	void aHeartbeatThatWaitsForAnAnswerDoesNotWaitForever() {
		new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(DataSourceTransactionManagerAutoConfiguration.class,
					BatchAutoConfiguration.class, BatchJdbcAutoConfiguration.class, BatchHarborAutoConfiguration.class))
			.withPropertyValues("spring.batch.job.enabled=false", "batchharbor.schema.initialize=true",
					"batchharbor.heartbeat.interval=500ms", "batchharbor.heartbeat.stale-after=6s")
			.withBean(DataSource.class, () -> this.pool)
			.run((context) -> {
				assertThat(context).hasNotFailed();
				try (Connection migration = this.postgres.getPostgresDatabase().getConnection()) {
					migration.setAutoCommit(false);
					migration.createStatement().execute("LOCK TABLE BATCHHARBOR_NODE");
					await().until(() -> this.jdbc.queryForObject(
							"SELECT COUNT(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Integer.class) > 0);
					this.network.loseConnections();
					migration.rollback();
				}
				for (int i = 0; i < 3; i++) {
					LocalDateTime last = lastHeartbeat();
					await().atMost(Duration.ofSeconds(5)).until(() -> lastHeartbeat().isAfter(last));
				}
			});
	}

	private LocalDateTime lastHeartbeat() {
		return this.jdbc.queryForObject("SELECT HEARTBEAT_AT FROM BATCHHARBOR_NODE", LocalDateTime.class);
	}

	/** Stands between the pool and the database. */
	private static class Network {

		private final ServerSocket server = new ServerSocket(0);

		private final List<Link> links = new CopyOnWriteArrayList<>();

		Network(int databasePort) throws IOException {
			start(() -> {
				while (true) {
					Link link = new Link(this.server.accept(), new Socket("localhost", databasePort));
					this.links.add(link);
					start(() -> link.copy(link.client, link.database));
					start(() -> link.copy(link.database, link.client));
				}
			});
		}

		int port() {
			return this.server.getLocalPort();
		}

		void loseConnections() throws IOException {
			for (Link link : this.links) {
				link.lost = true;
				link.database.close();
			}
		}

		void close() throws IOException {
			this.server.close();
			for (Link link : this.links) {
				link.client.close();
				link.database.close();
			}
		}

		private static void start(IoTask task) {
			Thread thread = new Thread(() -> {
				try {
					task.run();
				}
				catch (IOException ex) {
					// closed
				}
			});
			thread.setDaemon(true);
			thread.start();
		}

	}

	private interface IoTask {

		void run() throws IOException;

	}

	private static class Link {

		private final Socket client;

		private final Socket database;

		private volatile boolean lost;

		Link(Socket client, Socket database) {
			this.client = client;
			this.database = database;
		}

		void copy(Socket from, Socket to) throws IOException {
			byte[] buffer = new byte[8192];
			InputStream in = from.getInputStream();
			try {
				for (int read = in.read(buffer); read >= 0; read = in.read(buffer)) {
					if (!this.lost) {
						to.getOutputStream().write(buffer, 0, read);
					}
				}
			}
			finally {
				if (!this.lost) {
					to.close();
				}
			}
		}

	}

}
