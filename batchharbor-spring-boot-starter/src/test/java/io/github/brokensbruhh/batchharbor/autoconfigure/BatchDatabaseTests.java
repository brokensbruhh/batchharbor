package io.github.brokensbruhh.batchharbor.autoconfigure;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.query.BatchTables;
import org.junit.jupiter.api.Test;

import org.springframework.batch.core.configuration.annotation.EnableBatchProcessing;
import org.springframework.batch.core.configuration.annotation.EnableJdbcJobRepository;
import org.springframework.batch.core.configuration.support.JdbcDefaultBatchConfiguration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalStateException;
import static org.mockito.Mockito.mock;

class BatchDatabaseTests {

	private final DefaultListableBeanFactory beans = new DefaultListableBeanFactory();

	private final MockEnvironment environment = new MockEnvironment().withProperty("spring.batch.jdbc.table-prefix",
			"BOOT_");

	private final DataSource business = add("businessDatabase");

	private DataSource add(String name) {
		DataSource dataSource = mock(DataSource.class, name);
		this.beans.registerSingleton(name, dataSource);
		return dataSource;
	}

	private BatchDatabase find(ObjectProvider<DataSource> batchDataSource) {
		return BatchDatabase.find(this.beans, this.beans.getBeanProvider(DataSource.class), batchDataSource,
				this.environment, null);
	}

	private BatchDatabase find() {
		return find(new StaticListableBeanFactory().getBeanProvider(DataSource.class));
	}

	@Test
	void readsTheAnnotationOfSpringBatch() {
		DataSource batch = add("batchDatabase");
		this.beans.registerSingleton("application", new AnnotatedApplication());
		this.beans.addEmbeddedValueResolver((value) -> value.replace("${prefix}", "APP_"));

		BatchDatabase found = find();

		assertThat(found.dataSource()).isSameAs(batch);
		assertThat(found.tables().jobExecution()).isEqualTo("APP_JOB_EXECUTION");
		assertThat(found.ownTables().node()).isEqualTo("APP_BATCHHARBOR_NODE");
	}

	/** Then Spring Boot creates the repository, and it does not read the annotation. */
	@Test
	void ignoresTheAnnotationWithoutEnableBatchProcessing() {
		this.beans.registerSingleton("application", new HalfAnnotatedApplication());
		assertThat(find().tables().jobExecution()).isEqualTo("BOOT_JOB_EXECUTION");
	}

	/** Then Spring Boot does not configure Spring Batch, and its settings mean nothing. */
	@Test
	void asksTheConfigurationOfTheApplication() {
		DataSource batch = add("batchDatabase");
		this.beans.registerSingleton("application", new OwnConfiguration(batch));

		BatchDatabase found = find();

		assertThat(found.dataSource()).isSameAs(batch);
		assertThat(found.tables().jobExecution()).isEqualTo("OWN_JOB_EXECUTION");
		assertThat(found.ownTables().node()).isEqualTo("OWN_BATCHHARBOR_NODE");
	}

	@Test
	void otherwiseUsesTheSettingsOfSpringBoot() {
		assertThat(find().dataSource()).isSameAs(this.business);
		assertThat(find().tables().jobExecution()).isEqualTo("BOOT_JOB_EXECUTION");

		DataSource batch = add("batchDatabase");
		StaticListableBeanFactory qualified = new StaticListableBeanFactory();
		qualified.addBean("batchDatabase", batch);
		assertThat(find(qualified.getBeanProvider(DataSource.class)).dataSource()).isSameAs(batch);
	}

	@Test
	void usesTheDefaultPrefix() {
		BatchDatabase found = BatchDatabase.find(this.beans, this.beans.getBeanProvider(DataSource.class),
				new StaticListableBeanFactory().getBeanProvider(DataSource.class), new MockEnvironment(), null);
		assertThat(found.tables().jobExecution()).isEqualTo(BatchTables.DEFAULT_PREFIX + "JOB_EXECUTION");
		assertThat(found.ownTables().node()).isEqualTo("BATCHHARBOR_NODE");
	}

	@Test
	void ownTablesMayHaveAnotherPrefix() {
		BatchDatabase found = BatchDatabase.find(this.beans, this.beans.getBeanProvider(DataSource.class),
				new StaticListableBeanFactory().getBeanProvider(DataSource.class), this.environment, "ops.BH_");
		assertThat(found.tables().jobExecution()).isEqualTo("BOOT_JOB_EXECUTION");
		assertThat(found.ownTables().audit()).isEqualTo("ops.BH_AUDIT");
	}

	@Test
	void asksWhichDatabaseToUse() {
		add("batchDatabase");
		assertThatIllegalStateException().isThrownBy(this::find)
			.withMessageContaining("[businessDatabase, batchDatabase]")
			.withMessageContaining("@BatchDataSource");
	}

	private static final class OwnConfiguration extends JdbcDefaultBatchConfiguration {

		private final DataSource dataSource;

		OwnConfiguration(DataSource dataSource) {
			this.dataSource = dataSource;
		}

		@Override
		protected DataSource getDataSource() {
			return this.dataSource;
		}

		@Override
		protected String getTablePrefix() {
			return "OWN_";
		}

	}

	@EnableBatchProcessing
	@EnableJdbcJobRepository(dataSourceRef = "batchDatabase", tablePrefix = "${prefix}")
	private static final class AnnotatedApplication {

	}

	@EnableJdbcJobRepository(tablePrefix = "IGNORED_")
	private static final class HalfAnnotatedApplication {

	}

}
