package io.github.brokensbruhh.batchharbor.query;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class BatchTablesTests {

	@ParameterizedTest
	@ValueSource(strings = { "BATCH_", "acme.JOB_2_", "" })
	void acceptsPrefixesSpringBatchDocuments(String prefix) {
		assertThat(new BatchTables(prefix).jobExecution()).isEqualTo(prefix + "JOB_EXECUTION");
	}

	@ParameterizedTest
	@ValueSource(strings = { "BATCH_; DROP TABLE X; --", "A B", "x'", "\"q\".", "BATCH_\n" })
	void rejectsAnythingThatCouldBeSql(String prefix) {
		assertThatIllegalArgumentException().isThrownBy(() -> new BatchTables(prefix));
	}

}
