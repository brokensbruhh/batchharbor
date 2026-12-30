package io.github.brokensbruhh.batchharbor.node;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.Locale;

import javax.sql.DataSource;

/**
 * The few SQL expressions that differ between supported databases. Time is always taken
 * from the database in UTC: clocks and time zones of application nodes may differ.
 */
public enum DatabaseDialect {

	POSTGRESQL("postgresql", "(CURRENT_TIMESTAMP AT TIME ZONE 'UTC')",
			"EXTRACT(EPOCH FROM ((CURRENT_TIMESTAMP AT TIME ZONE 'UTC') - n.HEARTBEAT_AT)) * 1000", "", ""),

	MYSQL("mysql", "UTC_TIMESTAMP(3)", "TIMESTAMPDIFF(MICROSECOND, n.HEARTBEAT_AT, UTC_TIMESTAMP(3)) / 1000",
			"/*+ NO_BNL() */ ", "STRAIGHT_JOIN ");

	private final String id;

	private final String utcNow;

	private final String heartbeatAgeMillis;

	private final String keepOrderHint;

	private final String straightJoin;

	DatabaseDialect(String id, String utcNow, String heartbeatAgeMillis, String keepOrderHint, String straightJoin) {
		this.id = id;
		this.utcNow = utcNow;
		this.heartbeatAgeMillis = heartbeatAgeMillis;
		this.keepOrderHint = keepOrderHint;
		this.straightJoin = straightJoin;
	}

	public String schemaLocation() {
		return "io/github/brokensbruhh/batchharbor/schema-" + this.id + ".sql";
	}

	/** The current time without a zone. */
	public String utcNow() {
		return this.utcNow;
	}

	/** Age of the last heartbeat, for a query where the table of nodes has the alias n. */
	public String heartbeatAgeMillis() {
		return this.heartbeatAgeMillis;
	}

	/**
	 * Goes right after SELECT. MySQL prefers a hash join with the tiny node table, loses the
	 * order of the primary key and sorts the whole history to return one page.
	 */
	public String keepOrderHint() {
		return this.keepOrderHint;
	}

	/**
	 * Goes after the hint. MySQL may begin with all instances of a frequent job and sort their
	 * executions, although the newest ones are at the end of the first table.
	 */
	public String straightJoin() {
		return this.straightJoin;
	}

	public static DatabaseDialect detect(DataSource dataSource) {
		try (Connection connection = dataSource.getConnection()) {
			return fromProductName(connection.getMetaData().getDatabaseProductName());
		}
		catch (SQLException ex) {
			throw new IllegalStateException("BatchHarbor could not detect the database type", ex);
		}
	}

	static DatabaseDialect fromProductName(String productName) {
		return switch (productName.toLowerCase(Locale.ROOT)) {
			case "postgresql" -> POSTGRESQL;
			case "mysql", "mariadb" -> MYSQL;
			default -> throw new IllegalStateException("BatchHarbor does not support database '" + productName
					+ "'. Supported: PostgreSQL, MySQL. Set batchharbor.enabled=false to turn BatchHarbor off.");
		};
	}

}
