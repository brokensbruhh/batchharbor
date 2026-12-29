package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;

import javax.sql.DataSource;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.util.ClassUtils;

/**
 * Closes a connection if the database stops answering. When a server disappears without closing
 * its connections, for example during a failover, the thread that waits for an answer would wait
 * forever.
 *
 * <p>Works only with HikariCP, which resets the timeout when a connection returns to the pool.
 */
final class NetworkTimeoutDataSource extends DelegatingDataSource {

	private static final Log logger = LogFactory.getLog(NetworkTimeoutDataSource.class);

	private final int timeoutMillis;

	private NetworkTimeoutDataSource(DataSource dataSource, int timeoutMillis) {
		super(dataSource);
		this.timeoutMillis = timeoutMillis;
	}

	/**
	 * @param queryTimeout when a query is cancelled. The connection has to live a little longer:
	 * if it is closed first, the query stays on the server, for example waiting for a lock
	 */
	static DataSource wrap(DataSource dataSource, Duration queryTimeout) {
		if (!ClassUtils.isPresent("com.zaxxer.hikari.HikariDataSource", NetworkTimeoutDataSource.class.getClassLoader())
				|| DirectHeartbeat.findPool(dataSource) == null) {
			return dataSource;
		}
		if (dataSource instanceof TransactionAwareDataSourceProxy proxy && proxy.getTargetDataSource() != null) {
			// JdbcTransactionManager does the same: a commit through the proxy would commit a
			// transaction of the application.
			return wrap(proxy.getTargetDataSource(), queryTimeout);
		}
		return new NetworkTimeoutDataSource(dataSource, Math.toIntExact(queryTimeout.toMillis() * 3 / 2));
	}

	@Override
	public Connection getConnection() throws SQLException {
		Connection connection = super.getConnection();
		try {
			connection.setNetworkTimeout(Runnable::run, this.timeoutMillis);
		}
		catch (SQLException | RuntimeException | AbstractMethodError ex) {
			// Some drivers and wrappers do not support it. An exception here would take the connection
			// out of the pool for good.
			logger.debug("Could not set a network timeout", ex);
		}
		return connection;
	}

}
