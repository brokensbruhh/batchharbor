package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.sql.SQLException;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.AuditRepository;
import io.github.brokensbruhh.batchharbor.cleanup.NodeCleanup;
import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.node.NodeTrackingListener;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.support.AbstractBeanDefinition;
import org.springframework.beans.factory.support.AutowireCandidateQualifier;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.batch.jdbc.autoconfigure.BatchDataSource;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.web.servlet.function.RouterFunction;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

class BatchHarborAutoConfigurationTests {

	private final ApplicationContextRunner withoutBatch = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(BatchHarborAutoConfiguration.class,
				BatchHarborWebAutoConfiguration.class, BatchHarborObservabilityAutoConfiguration.class));

	private final ApplicationContextRunner withBatch = this.withoutBatch
		.withBean(DataSource.class, () -> database("PostgreSQL"))
		.withBean(JobRepository.class, () -> mock(JobRepository.class))
		.withBean(JobOperator.class, () -> mock(JobOperator.class))
		.withBean(NodeRepository.class, () -> mock(NodeRepository.class));

	private static DataSource database(String productName) {
		try {
			DataSource dataSource = mock(DataSource.class, RETURNS_DEEP_STUBS);
			given(dataSource.getConnection().getMetaData().getDatabaseProductName()).willReturn(productName);
			return dataSource;
		}
		catch (SQLException ex) {
			throw new IllegalStateException(ex);
		}
	}

	@Test
	void configuresQueriesAndActionsWithoutAWebApplication() {
		this.withBatch.run((context) -> assertThat(context).hasSingleBean(ExecutionQueryRepository.class)
			.hasSingleBean(ActionService.class)
			.hasSingleBean(SecretMasker.class)
			.doesNotHaveBean(RouterFunction.class));
		this.withBatch.withClassLoader(new FilteredClassLoader("org.springframework.web", "jakarta.servlet"))
			.run((context) -> assertThat(context).hasSingleBean(ExecutionQueryRepository.class)
				.hasSingleBean(SecretMasker.class)
				.hasSingleBean(NodeTrackingListener.class)
				.hasSingleBean(AuditRepository.class)
				.hasSingleBean(ActionService.class));
		this.withBatch.withClassLoader(new FilteredClassLoader("io.micrometer", "org.springframework.boot.health"))
			.run((context) -> assertThat(context).hasNotFailed()
				.hasSingleBean(ExecutionQueryRepository.class)
				.hasSingleBean(ActionService.class));
	}

	@Test
	void staysAwayWithoutSpringBatchOrWhenDisabled() {
		this.withoutBatch.run((context) -> assertThat(context).hasNotFailed()
			.doesNotHaveBean(ExecutionQueryRepository.class));
		this.withBatch.withPropertyValues("batchharbor.enabled=false")
			.run((context) -> assertThat(context).hasNotFailed().doesNotHaveBean(ExecutionQueryRepository.class));
	}

	@Test
	void readsAndValidatesTheTablePrefixOfSpringBatch() {
		this.withBatch.withPropertyValues("spring.batch.jdbc.table-prefix=X; DROP TABLE Y")
			.run((context) -> assertThat(context).getFailure()
				.rootCause()
				.hasMessageContaining("Invalid Spring Batch table prefix"));
	}

	@Test
	void usesTheDatabaseOfSpringBatchWhenThereAreTwo() {
		this.withBatch
			.withBean("batchDatabase", DataSource.class, () -> database("MySQL"),
					(definition) -> ((AbstractBeanDefinition) definition)
						.addQualifier(new AutowireCandidateQualifier(BatchDataSource.class)),
					(definition) -> ((AbstractBeanDefinition) definition).setDefaultCandidate(false))
			.run((context) -> assertThat(context).getBean(DatabaseDialect.class).isEqualTo(DatabaseDialect.MYSQL));
	}

	@Test
	void rejectsAPathThatWouldCoverTheApplication() {
		for (String path : new String[] { "/", "", "batch", "/batch/", "/a/{b}", "/**" }) {
			this.withBatch.withPropertyValues("batchharbor.path=" + path)
				.run((context) -> assertThat(context).getFailure()
					.rootCause()
					.hasMessageContaining("Invalid batchharbor.path"));
		}
	}

	@ParameterizedTest
	@CsvSource({ "batchharbor.heartbeat.interval=0s, heartbeat.interval must be positive",
			"batchharbor.heartbeat.interval=31s, must be at least twice",
			"batchharbor.shutdown.timeout=500us, shutdown.timeout must be at least one millisecond",
			"batchharbor.cleanup.retention=1h, must be at least one day",
			"batchharbor.heartbeat.stale-after=5s, must be at least twice",
			"batchharbor.actions.pool-size=0, pool-size must be at least 1" })
	void rejectsDangerousSettings(String property, String message) {
		this.withBatch.withPropertyValues(property)
			.run((context) -> assertThat(context).getFailure().rootCause().hasMessageContaining(message));
	}

	@Test
	void readsTheTimeZone() {
		this.withBatch.withPropertyValues("batchharbor.time-zone=Europe/Moscow")
			.run((context) -> assertThat(context.getBean(BatchHarborProperties.class).timeZone())
				.hasToString("Europe/Moscow"));
		this.withBatch.withPropertyValues("batchharbor.time-zone=Nowhere/City")
			.run((context) -> assertThat(context).hasFailed());
	}

	@Test
	void cleanupCanBeTurnedOff() {
		this.withBatch.run((context) -> assertThat(context).hasSingleBean(NodeCleanup.class));
		this.withBatch.withPropertyValues("batchharbor.cleanup.enabled=false")
			.run((context) -> assertThat(context).hasNotFailed().doesNotHaveBean(NodeCleanup.class));
	}

	@Test
	void namesAnUnsupportedDatabase() {
		ApplicationContextRunner withH2 = new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(BatchHarborAutoConfiguration.class))
			.withBean(DataSource.class, () -> database("H2"))
			.withBean(JobRepository.class, () -> mock(JobRepository.class))
			.withBean(JobOperator.class, () -> mock(JobOperator.class));
		withH2.run((context) -> assertThat(context).getFailure()
			.rootCause()
			.hasMessageContaining("does not support database 'H2'"));
		withH2.withPropertyValues("batchharbor.enabled=false").run((context) -> assertThat(context).hasNotFailed());
	}

	@Test
	void usesTheDialectOfTheApplicationIfThereIsOne() {
		this.withBatch.withBean(DatabaseDialect.class, () -> DatabaseDialect.MYSQL)
			.run((context) -> assertThat(context).getBean(DatabaseDialect.class).isEqualTo(DatabaseDialect.MYSQL));
	}

}
