package io.github.brokensbruhh.batchharbor.node;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.regex.MatchResult;
import java.util.regex.Pattern;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.core.io.ClassPathResource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class BatchHarborTablesTests {

	@ParameterizedTest
	@CsvSource({ "BATCH_, BATCHHARBOR_NODE", "batch_, BATCHHARBOR_NODE", "'', BATCHHARBOR_NODE",
			"ORDERS_BATCH_, ORDERS_BATCHHARBOR_NODE", "orders.BATCH_, orders.BATCHHARBOR_NODE",
			"NIGHTLY_, NIGHTLY_BATCHHARBOR_NODE", "BATCH_2_, BATCH_2_BATCHHARBOR_NODE" })
	void namesFollowTheTablesOfSpringBatch(String batchPrefix, String node) {
		assertThat(BatchHarborTables.nextTo(batchPrefix).node()).isEqualTo(node);
	}

	@ParameterizedTest
	@ValueSource(strings = { "X; DROP TABLE Y; --", "A B", "x'", "BATCHHARBOR_\n" })
	void rejectsAnythingThatCouldBeSql(String prefix) {
		assertThatIllegalArgumentException().isThrownBy(() -> new BatchHarborTables(prefix));
	}

	@Test
	void rejectsAPrefixThatIsTooLong() {
		String longest = "ACME." + "X".repeat(45);
		assertThat(new BatchHarborTables(longest).node()).isEqualTo(longest + "NODE");
		assertThatIllegalArgumentException().isThrownBy(() -> new BatchHarborTables(longest + "X"))
			.withMessageContaining("batchharbor.schema.table-prefix");
	}

	@ParameterizedTest
	@EnumSource
	void everyNameFitsIntoTheDatabase(DatabaseDialect dialect) throws IOException {
		String script = new BatchHarborTables("ACME." + "X".repeat(45)).schema(dialect)
			.getContentAsString(StandardCharsets.UTF_8);
		assertThat(Pattern.compile("X{45}\\w+").matcher(script).results().map(MatchResult::group).distinct())
			.hasSize(6)
			.allMatch((name) -> name.length() <= 63);
	}

	@ParameterizedTest
	@EnumSource
	void scriptWithTheDefaultPrefixIsTheFileItself(DatabaseDialect dialect) throws IOException {
		String file = new ClassPathResource(dialect.schemaLocation()).getContentAsString(StandardCharsets.UTF_8);
		assertThat(BatchHarborTables.nextTo("BATCH_").schema(dialect).getContentAsString(StandardCharsets.UTF_8))
			.isEqualTo(file);
	}

	@Test
	void indexNamesHaveNoSchema() throws IOException {
		assertThat(BatchHarborTables.nextTo("ACME.JOB_BATCH_")
			.schema(DatabaseDialect.POSTGRESQL)
			.getContentAsString(StandardCharsets.UTF_8))
			.contains("CREATE TABLE IF NOT EXISTS ACME.JOB_BATCHHARBOR_NODE (")
			.contains("INDEX IF NOT EXISTS JOB_BATCHHARBOR_IX_EXECUTION_NODE ON ACME.JOB_BATCHHARBOR_EXECUTION_NODE (");
	}

}
