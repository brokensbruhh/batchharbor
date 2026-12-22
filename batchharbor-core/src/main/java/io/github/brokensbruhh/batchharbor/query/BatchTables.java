package io.github.brokensbruhh.batchharbor.query;

import java.util.regex.Pattern;

/**
 * Names of the Spring Batch tables. A table name cannot be a query parameter, so the prefix
 * is validated before it becomes part of SQL.
 */
public final class BatchTables {

	public static final String DEFAULT_PREFIX = "BATCH_";

	private static final Pattern VALID_PREFIX = Pattern.compile("[A-Za-z0-9_.]*");

	private final String prefix;

	public BatchTables(String prefix) {
		if (!VALID_PREFIX.matcher(prefix).matches()) {
			throw new IllegalArgumentException("Invalid Spring Batch table prefix '" + prefix
					+ "': only letters, digits, '_' and '.' are allowed");
		}
		this.prefix = prefix;
	}

	String jobInstance() {
		return this.prefix + "JOB_INSTANCE";
	}

	public String jobExecution() {
		return this.prefix + "JOB_EXECUTION";
	}

	String jobExecutionParams() {
		return this.prefix + "JOB_EXECUTION_PARAMS";
	}

	String stepExecution() {
		return this.prefix + "STEP_EXECUTION";
	}

}
