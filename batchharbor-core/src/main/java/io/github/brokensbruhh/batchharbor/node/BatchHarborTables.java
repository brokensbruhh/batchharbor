package io.github.brokensbruhh.batchharbor.node;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.Pattern;

import org.springframework.core.io.ByteArrayResource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.core.io.Resource;

/**
 * Names of the BatchHarbor tables. Ids of executions repeat in different sets of Spring Batch
 * tables, so every set has its own BatchHarbor tables next to it.
 */
public final class BatchHarborTables {

	private static final String DEFAULT_PREFIX = "BATCHHARBOR_";

	private static final Pattern VALID_PREFIX = Pattern.compile("[A-Za-z0-9_.]*");

	private static final Pattern NAME_IN_SCRIPT = Pattern.compile(DEFAULT_PREFIX + "(IX_)?");

	/** PostgreSQL cuts names after 63 characters, and MySQL does not accept more than 64. */
	private static final int MAX_PREFIX_LENGTH = 63 - "IX_AUDIT_EXECUTION".length();

	private final String prefix;

	public BatchHarborTables(String prefix) {
		if (!VALID_PREFIX.matcher(prefix).matches()) {
			throw new IllegalArgumentException("Invalid BatchHarbor table prefix '" + prefix
					+ "': only letters, digits, '_' and '.' are allowed");
		}
		this.prefix = prefix;
		if (withoutSchema().length() > MAX_PREFIX_LENGTH) {
			throw new IllegalArgumentException("BatchHarbor table prefix '" + prefix + "' is longer than "
					+ MAX_PREFIX_LENGTH + " characters. Set another one in batchharbor.schema.table-prefix");
		}
	}

	/** For example, ORDERS.BATCH_ gives ORDERS.BATCHHARBOR_, and NIGHTLY_ gives NIGHTLY_BATCHHARBOR_. */
	public static BatchHarborTables nextTo(String batchPrefix) {
		return new BatchHarborTables(batchPrefix.replaceFirst("(?i)BATCH_$", "") + DEFAULT_PREFIX);
	}

	public String node() {
		return this.prefix + "NODE";
	}

	public String executionNode() {
		return this.prefix + "EXECUTION_NODE";
	}

	public String audit() {
		return this.prefix + "AUDIT";
	}

	/** The script that creates the tables. */
	public Resource schema(DatabaseDialect dialect) {
		try {
			String script = new ClassPathResource(dialect.schemaLocation()).getContentAsString(StandardCharsets.UTF_8);
			return new ByteArrayResource(rename(script).getBytes(StandardCharsets.UTF_8), dialect.schemaLocation());
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

	/** An index is always in the schema of its table, and its own name must not have one. */
	private String rename(String script) {
		return NAME_IN_SCRIPT.matcher(script)
			.replaceAll((name) -> (name.group(1) != null) ? withoutSchema() + name.group(1) : this.prefix);
	}

	private String withoutSchema() {
		return this.prefix.substring(this.prefix.lastIndexOf('.') + 1);
	}

}
