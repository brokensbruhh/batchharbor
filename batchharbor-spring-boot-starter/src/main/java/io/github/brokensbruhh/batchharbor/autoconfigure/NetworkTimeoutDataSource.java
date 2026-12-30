package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;

import javax.sql.DataSource;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.SmartDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;

/**
 * Closes a connection if the database stops answering. When a server disappears without closing
 * its connections, for example during a failover, the thread that waits for an answer would wait
 * forever.
 *
 * <p>The former timeout comes back when the connection returns to the pool. HikariCP would do
 * it too, but other pools may not.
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
		if (dataSource instanceof TransactionAwareDataSourceProxy proxy && proxy.getTargetDataSource() != null) {
			// JdbcTransactionManager does the same: a commit through the proxy would commit a
			// transaction of the application.
			return wrap(proxy.getTargetDataSource(), queryTimeout);
		}
		if (dataSource instanceof SmartDataSource) {
			// Spring asks it whether to close the connection.
			return dataSource;
		}
		return new NetworkTimeoutDataSource(dataSource, Math.toIntExact(queryTimeout.toMillis() * 3 / 2));
	}

	@Override
	public Connection getConnection() throws SQLException {
		Connection connection = super.getConnection();
		try {
			int former = connection.getNetworkTimeout();
			connection.setNetworkTimeout(Runnable::run, this.timeoutMillis);
			return (Connection) Proxy.newProxyInstance(getClass().getClassLoader(), new Class<?>[] { Connection.class },
					new FormerTimeout(connection, former));
		}
		catch (SQLException | RuntimeException | AbstractMethodError ex) {
			// Some drivers and wrappers do not support it. An exception here would take the connection
			// out of the pool for good.
			logger.debug("Could not set a network timeout", ex);
			return connection;
		}
	}

	private static final class FormerTimeout implements InvocationHandler {

		private final Connection connection;

		private final int timeoutMillis;

		private boolean closed;

		private FormerTimeout(Connection connection, int timeoutMillis) {
			this.connection = connection;
			this.timeoutMillis = timeoutMillis;
		}

		@Override
		public @Nullable Object invoke(Object proxy, Method method, Object @Nullable [] args) throws Throwable {
			if (method.getDeclaringClass() == Object.class) {
				return switch (method.getName()) {
					case "equals" -> args != null && proxy == args[0];
					case "hashCode" -> System.identityHashCode(proxy);
					default -> "Connection with a network timeout [" + this.connection + "]";
				};
			}
			if (method.getName().equals("close") && !this.closed) {
				this.closed = true;
				restore();
			}
			try {
				return method.invoke(this.connection, args);
			}
			catch (InvocationTargetException ex) {
				throw ex.getTargetException();
			}
		}

		private void restore() {
			try {
				this.connection.setNetworkTimeout(Runnable::run, this.timeoutMillis);
			}
			catch (SQLException | RuntimeException ex) {
				logger.debug("Could not restore the network timeout of a broken connection", ex);
			}
		}

	}

}
