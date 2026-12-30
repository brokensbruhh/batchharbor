package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLFeatureNotSupportedException;
import java.time.Duration;
import java.util.HashSet;
import java.util.List;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariDataSource;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.SingleConnectionDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.jdbc.support.JdbcTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class NetworkTimeoutDataSourceTests {

	private static final Duration QUERY_TIMEOUT = Duration.ofSeconds(10);

	private EmbeddedPostgres postgres;

	private HikariDataSource pool;

	@BeforeAll
	void startPostgres() throws IOException {
		this.postgres = EmbeddedPostgres.start();
	}

	@AfterAll
	void stopPostgres() throws IOException {
		this.postgres.close();
	}

	@BeforeEach
	void createPool() {
		this.pool = new HikariDataSource();
		this.pool.setDataSource(this.postgres.getPostgresDatabase());
	}

	@AfterEach
	void closePool() {
		this.pool.close();
	}

	@ParameterizedTest
	@NullSource
	@ValueSource(strings = "SELECT 1")
	void theApplicationGetsTheConnectionWithoutTheTimeout(String testQuery) throws Exception {
		this.pool.setMaximumPoolSize(1);
		this.pool.setConnectionTestQuery(testQuery);
		try (Connection connection = NetworkTimeoutDataSource.wrap(new DelegatingDataSource(this.pool), QUERY_TIMEOUT)
			.getConnection()) {
			assertThat(connection.getNetworkTimeout()).isEqualTo(15_000);
		}
		try (Connection connection = this.pool.getConnection()) {
			assertThat(connection.getNetworkTimeout()).isZero();
		}
	}

	@Test
	void aPoolThatResetsNothingGetsTheFormerTimeoutBack() throws Exception {
		try (Connection physical = this.postgres.getPostgresDatabase().getConnection()) {
			physical.setNetworkTimeout(Runnable::run, 60_000);
			DataSource other = new DelegatingDataSource(new SingleConnectionDataSource(physical, true));

			Connection connection = NetworkTimeoutDataSource.wrap(other, QUERY_TIMEOUT).getConnection();
			assertThat(physical.getNetworkTimeout()).isEqualTo(15_000);
			connection.close();
			assertThat(physical.getNetworkTimeout()).isEqualTo(60_000);

			// Someone else may already use it.
			physical.setNetworkTimeout(Runnable::run, 5_000);
			connection.close();
			assertThat(physical.getNetworkTimeout()).isEqualTo(5_000);
		}
	}

	/** Pools and wrappers keep connections in collections. */
	@Test
	void aConnectionIsEqualOnlyToItself() throws Exception {
		DataSource ours = NetworkTimeoutDataSource.wrap(this.pool, QUERY_TIMEOUT);
		try (Connection first = ours.getConnection(); Connection second = ours.getConnection()) {
			assertThat(first).isEqualTo(first).isNotEqualTo(second).isNotEqualTo(null).hasSameHashCodeAs(first);
			assertThat(new HashSet<>(List.of(first, second))).contains(first, second);
			assertThat(first).asString().contains("HikariProxyConnection");
		}
	}

	/** Spring asks it whether to close the connection. */
	@Test
	void leavesASmartDataSourceAlone() {
		SingleConnectionDataSource single = new SingleConnectionDataSource();
		assertThat(NetworkTimeoutDataSource.wrap(single, QUERY_TIMEOUT)).isSameAs(single);
	}

	@ParameterizedTest
	@ValueSource(classes = { SQLFeatureNotSupportedException.class, UnsupportedOperationException.class,
			AbstractMethodError.class })
	void givesTheConnectionBackIfTheDriverHasNoSuchTimeout(Class<? extends Throwable> problem) throws Exception {
		Connection connection = mock(Connection.class);
		given(connection.isValid(anyInt())).willReturn(true);
		willThrow(problem).given(connection).setNetworkTimeout(any(), anyInt());
		DataSource driver = mock(DataSource.class);
		given(driver.getConnection()).willReturn(connection);
		this.pool.setDataSource(driver);

		NetworkTimeoutDataSource.wrap(this.pool, QUERY_TIMEOUT).getConnection().close();

		assertThat(this.pool.getHikariPoolMXBean().getActiveConnections()).isZero();
	}

	@Test
	void doesNotCommitATransactionOfTheApplication() {
		JdbcTemplate jdbc = new JdbcTemplate(this.pool);
		jdbc.execute("CREATE TABLE ORDERS (ID INT)");
		DataSource ours = NetworkTimeoutDataSource.wrap(new TransactionAwareDataSourceProxy(this.pool), QUERY_TIMEOUT);

		new TransactionTemplate(new JdbcTransactionManager(this.pool)).executeWithoutResult((status) -> {
			jdbc.update("INSERT INTO ORDERS VALUES (1)");
			new TransactionTemplate(new JdbcTransactionManager(ours))
				.executeWithoutResult((inner) -> new JdbcTemplate(ours).update("INSERT INTO ORDERS VALUES (2)"));
			status.setRollbackOnly();
		});

		assertThat(jdbc.queryForList("SELECT ID FROM ORDERS", Integer.class)).containsExactly(2);
	}

}
