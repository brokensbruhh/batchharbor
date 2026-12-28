package io.github.brokensbruhh.batchharbor.action;

import java.io.IOException;
import java.util.List;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;

import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.init.DatabasePopulatorUtils;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

import static org.assertj.core.api.Assertions.assertThat;

@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AuditRepositoryTests {

	private EmbeddedPostgres postgres;

	private JdbcTemplate jdbc;

	private AuditRepository audit;

	@BeforeAll
	void startPostgres() throws IOException {
		this.postgres = EmbeddedPostgres.start();
		DataSource dataSource = this.postgres.getPostgresDatabase();
		DatabasePopulatorUtils.execute(
				new ResourceDatabasePopulator(new ClassPathResource(DatabaseDialect.POSTGRESQL.schemaLocation())),
				dataSource);
		this.jdbc = new JdbcTemplate(dataSource);
		this.audit = new AuditRepository(dataSource, DatabaseDialect.POSTGRESQL, BatchHarborTables.nextTo("BATCH_"),
				new SecretMasker(List.of("iban")));
	}

	@AfterAll
	void stopPostgres() throws IOException {
		if (this.postgres != null) {
			this.postgres.close();
		}
	}

	@Test
	void hidesSecretsInSavedReason() {
		ActionRequest request = new ActionRequest("audit-mask-1", 10L, ActionType.RESTART, "operator",
				"retrying with password=hunter2, Authorization: Bearer eyJhbGciOi.J9-x_y and iban=KZ123456", null);

		this.audit.begin(request, "node-1", null, new GeneratedKeyHolder());

		String stored = this.jdbc.queryForObject("SELECT REASON FROM BATCHHARBOR_AUDIT WHERE ACTION_KEY = ?",
				String.class, "audit-mask-1");
		assertThat(stored)
			.isEqualTo("retrying with password=******, Authorization: Bearer ****** and iban=******");
		assertThat(stored).doesNotContain("hunter2", "eyJhbGciOi.J9-x_y", "KZ123456");
		assertThat(this.audit.find("audit-mask-1")).get().extracting(ActionRecord::reason).isEqualTo(stored);
	}

	@Test
	void hidesSecretsBeforeCuttingLongReason() {
		String reason = "x".repeat(AuditRepository.MAX_TEXT_LENGTH - "password=".length() - SecretMasker.MASK.length())
				+ "password=supersecretvalue trailing";
		ActionRequest request = new ActionRequest("audit-mask-2", 11L, ActionType.STOP, "operator", reason, null);

		this.audit.begin(request, "node-1", null, new GeneratedKeyHolder());

		String stored = this.jdbc.queryForObject("SELECT REASON FROM BATCHHARBOR_AUDIT WHERE ACTION_KEY = ?",
				String.class, "audit-mask-2");
		assertThat(stored).hasSize(AuditRepository.MAX_TEXT_LENGTH);
		assertThat(stored).doesNotContain("supersecret");
		assertThat(stored).endsWith("password=" + SecretMasker.MASK);
	}

	/** After an error of the commit the same key may already belong to the next click. */
	@Test
	void cancelsOnlyItsOwnRecord() {
		ActionRequest request = new ActionRequest("audit-cancel", 12L, ActionType.STOP, "operator", null, null);
		KeyHolder first = new GeneratedKeyHolder();
		this.audit.begin(request, "node-1", null, first);
		this.audit.cancel(first.getKey().longValue());
		assertThat(this.audit.find("audit-cancel")).isEmpty();

		KeyHolder second = new GeneratedKeyHolder();
		this.audit.begin(request, "node-1", null, second);
		this.audit.cancel(first.getKey().longValue());
		assertThat(this.audit.find("audit-cancel")).isPresent();

		this.audit.finish("audit-cancel", ActionStatus.SUCCEEDED, null, null);
		this.audit.cancel(second.getKey().longValue());
		assertThat(this.audit.find("audit-cancel")).as("an action that is over stays in the journal").isPresent();
	}

}
