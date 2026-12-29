package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.time.Duration;

import javax.sql.DataSource;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariConfigMXBean;
import com.zaxxer.hikari.HikariDataSource;
import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.boot.jdbc.DataSourceUnwrapper;

/**
 * Sends a heartbeat when a HikariCP pool has no connection that works. Opens one connection
 * with the current settings of the pool and closes it after the update.
 */
final class DirectHeartbeat implements NodeHeartbeat.Fallback {

	private static final Log logger = LogFactory.getLog(DirectHeartbeat.class);

	private final DataSource dataSource;

	private final DatabaseDialect dialect;

	private final BatchHarborTables tables;

	private final Duration queryTimeout;

	DirectHeartbeat(DataSource dataSource, DatabaseDialect dialect, BatchHarborTables tables, Duration queryTimeout) {
		this.dataSource = dataSource;
		this.dialect = dialect;
		this.tables = tables;
		this.queryTimeout = queryTimeout;
	}

	@Override
	public boolean heartbeat(String nodeId, String hostName) {
		HikariDataSource pool = findPool(this.dataSource);
		if (pool == null) {
			return false;
		}
		try (HikariDataSource direct = new HikariDataSource(singleConnection(pool))) {
			new NodeRepository(NetworkTimeoutDataSource.wrap(direct, this.queryTimeout), this.dialect, this.tables,
					this.queryTimeout)
				.heartbeat(nodeId, hostName);
		}
		return true;
	}

	/** The heartbeat is late by the time spent waiting for the pool. */
	void checkTimeouts(Duration interval, Duration staleAfter) {
		HikariDataSource pool = findPool(this.dataSource);
		if (pool == null) {
			return;
		}
		Duration timeout = Duration.ofMillis(pool.getConnectionTimeout());
		if (interval.plus(timeout).compareTo(staleAfter) >= 0) {
			logger.warn("With all connections in use this node may look dead to other nodes: "
					+ "batchharbor.heartbeat.interval (" + interval + ") plus the connection timeout of the pool ("
					+ timeout + ") must be less than batchharbor.heartbeat.stale-after (" + staleAfter + ")");
		}
	}

	static @Nullable HikariDataSource findPool(DataSource dataSource) {
		return DataSourceUnwrapper.unwrap(dataSource, HikariConfigMXBean.class, HikariDataSource.class);
	}

	private static HikariConfig singleConnection(HikariDataSource pool) {
		HikariConfig config = new HikariConfig();
		pool.copyStateTo(config);
		// A subclass may issue short-lived passwords.
		config.setCredentials(pool.getCredentials());
		config.setPoolName("batchharbor-heartbeat");
		config.setMaximumPoolSize(1);
		// With 0 the first connection is only a check: HikariCP closes it and opens another one.
		config.setMinimumIdle(1);
		// Means nothing here, but HikariCP may warn about it at every heartbeat.
		config.setIdleTimeout(0);
		config.setInitializationFailTimeout(1);
		config.setLeakDetectionThreshold(0);
		config.setRegisterMbeans(false);
		config.setHealthCheckRegistry(null);
		// HikariCP allows only one of the two and rejects a setter call while the other is set.
		if (config.getMetricRegistry() != null) {
			config.setMetricRegistry(null);
		}
		else {
			config.setMetricsTrackerFactory(null);
		}
		// connectionTimeout stays: HikariCP passes it to DriverManager, which is global.
		return config;
	}

}
