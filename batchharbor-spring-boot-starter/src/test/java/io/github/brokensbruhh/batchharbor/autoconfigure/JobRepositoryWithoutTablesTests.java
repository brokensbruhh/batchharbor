package io.github.brokensbruhh.batchharbor.autoconfigure;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeTrackingListener;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.extension.ExtendWith;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.batch.core.configuration.annotation.EnableBatchProcessing;
import org.springframework.batch.core.configuration.annotation.EnableJdbcJobRepository;
import org.springframework.batch.core.configuration.annotation.EnableMongoJobRepository;
import org.springframework.batch.core.configuration.support.DefaultBatchConfiguration;
import org.springframework.batch.core.configuration.support.JdbcDefaultBatchConfiguration;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.JdbcJobRepositoryFactoryBean;
import org.springframework.batch.core.repository.support.MongoJobRepositoryFactoryBean;
import org.springframework.batch.core.repository.support.ResourcelessJobRepository;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.batch.autoconfigure.BatchAutoConfiguration;
import org.springframework.boot.batch.jdbc.autoconfigure.BatchJdbcAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceTransactionManagerAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.transaction.autoconfigure.TransactionAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.util.ClassUtils;

import static org.assertj.core.api.Assertions.assertThat;

/** Since version 6 Spring Batch keeps jobs in memory unless it is told to use a database. */
@ExtendWith(OutputCaptureExtension.class)
class JobRepositoryWithoutTablesTests {

	private static EmbeddedPostgres postgres;

	private final ApplicationContextRunner application = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(DataSourceAutoConfiguration.class,
				DataSourceTransactionManagerAutoConfiguration.class, TransactionAutoConfiguration.class,
				BatchAutoConfiguration.class, BatchJdbcAutoConfiguration.class, BatchHarborAutoConfiguration.class))
		.withPropertyValues("spring.datasource.url=" + postgres.getJdbcUrl("postgres", "postgres"),
				"spring.batch.jdbc.initialize-schema=always", "batchharbor.schema.initialize=true");

	@BeforeAll
	static void startDatabase() throws Exception {
		postgres = EmbeddedPostgres.start();
	}

	@AfterAll
	static void stopDatabase() throws Exception {
		postgres.close();
	}

	@ParameterizedTest
	@ValueSource(classes = { InMemory.class, InMemoryByInheritance.class, OwnInMemory.class, AnnotationsApart.class,
			TwoDatabases.class })
	void turnsOffAndTellsWhy(Class<?> configuration, CapturedOutput output) {
		this.application.withUserConfiguration(configuration).run((context) -> {
			assertThat(context).hasNotFailed()
				.hasSingleBean(JobOperator.class)
				.doesNotHaveBean(ExecutionQueryRepository.class)
				.doesNotHaveBean(NodeHeartbeat.class)
				.doesNotHaveBean(NodeTrackingListener.class);
			assertThat(new JdbcTemplate(postgres.getPostgresDatabase()).queryForList(
					"SELECT table_name FROM information_schema.tables WHERE table_name LIKE 'batchharbor%'"))
				.isEmpty();
		});
		assertThat(output).containsOnlyOnce("BatchHarbor is off").contains("@EnableJdbcJobRepository");
	}

	/** There is no driver of MongoDB in the tests, so the application itself does not start. */
	@ParameterizedTest
	@ValueSource(classes = { InMongo.class, OwnInMongo.class })
	void turnsOffForMongoDb(Class<?> configuration, CapturedOutput output) {
		this.application.withUserConfiguration(configuration)
			.run((context) -> assertThat(output).contains("BatchHarbor is off"));
		assertThat(OnJobTablesCondition.WITHOUT_TABLES).allMatch((it) -> ClassUtils.isPresent(it, null));
	}

	@ParameterizedTest
	@ValueSource(classes = { ByAnnotation.class, ByInheritance.class, OwnRepository.class, OverriddenRepository.class,
			RepositoryWithParameters.class })
	void worksWithEveryRepositoryThatHasTables(Class<?> configuration, CapturedOutput output) {
		this.application.withUserConfiguration(configuration)
			.withPropertyValues("batchharbor.schema.initialize=false")
			.run((context) -> assertThat(context).hasNotFailed()
				.hasSingleBean(ExecutionQueryRepository.class)
				.hasSingleBean(NodeTrackingListener.class));
		assertThat(output).doesNotContain("BatchHarbor is off");
	}

	@Configuration
	@EnableBatchProcessing
	static class InMemory {

	}

	@Configuration
	static class InMemoryByInheritance extends DefaultBatchConfiguration {

	}

	@Configuration
	@EnableBatchProcessing
	static class OwnInMemory {

		@Bean
		ResourcelessJobRepository jobRepository() {
			return new ResourcelessJobRepository();
		}

	}

	/** Spring Batch reads the second annotation only on the class that has the first one. */
	@Configuration
	@EnableBatchProcessing
	@Import(AnnotationsApart.Settings.class)
	static class AnnotationsApart {

		@Configuration
		@EnableJdbcJobRepository
		static class Settings {

		}

	}

	@Configuration
	@EnableBatchProcessing
	@EnableMongoJobRepository
	static class InMongo {

	}

	@Configuration
	@EnableBatchProcessing
	static class OwnInMongo {

		@Bean
		static MongoJobRepositoryFactoryBean jobRepository() {
			return new MongoJobRepositoryFactoryBean();
		}

	}

	/** Spring Boot creates no transaction manager for them, and without it there is no JDBC repository. */
	@Configuration
	static class TwoDatabases {

		@Bean
		DataSource orders() {
			return postgres.getPostgresDatabase();
		}

		@Bean
		DataSource customers() {
			return postgres.getPostgresDatabase();
		}

	}

	@Configuration
	@EnableBatchProcessing
	@EnableJdbcJobRepository
	static class ByAnnotation {

	}

	@Configuration
	static class ByInheritance extends JdbcDefaultBatchConfiguration {

	}

	/** The annotation leaves the repository of the application alone. */
	@Configuration
	@EnableBatchProcessing
	static class OwnRepository {

		@Bean
		static JdbcJobRepositoryFactoryBean jobRepository(DataSource dataSource,
				PlatformTransactionManager transactionManager) {
			return jdbcRepository(dataSource, transactionManager);
		}

	}

	@Configuration
	static class OverriddenRepository extends DefaultBatchConfiguration {

		@Override
		public JobRepository jobRepository() {
			try {
				JdbcJobRepositoryFactoryBean repository = jdbcRepository(
						this.applicationContext.getBean(DataSource.class),
						this.applicationContext.getBean(PlatformTransactionManager.class));
				repository.afterPropertiesSet();
				return repository.getObject();
			}
			catch (Exception ex) {
				throw new IllegalStateException(ex);
			}
		}

	}

	/** Spring calls this method and not the inherited one without parameters. */
	@Configuration
	static class RepositoryWithParameters extends DefaultBatchConfiguration {

		@Bean
		JobRepository jobRepository(DataSource dataSource, PlatformTransactionManager transactionManager)
				throws Exception {
			JdbcJobRepositoryFactoryBean repository = jdbcRepository(dataSource, transactionManager);
			repository.afterPropertiesSet();
			return repository.getObject();
		}

	}

	private static JdbcJobRepositoryFactoryBean jdbcRepository(DataSource dataSource,
			PlatformTransactionManager transactionManager) {
		JdbcJobRepositoryFactoryBean repository = new JdbcJobRepositoryFactoryBean();
		repository.setDataSource(dataSource);
		repository.setTransactionManager(transactionManager);
		return repository;
	}

}
