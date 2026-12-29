package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.lang.reflect.Method;
import java.time.Duration;
import java.util.List;
import java.util.Objects;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.query.BatchTables;
import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.configuration.annotation.EnableBatchProcessing;
import org.springframework.batch.core.configuration.annotation.EnableJdbcJobRepository;
import org.springframework.batch.core.configuration.support.JdbcDefaultBatchConfiguration;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.core.env.Environment;
import org.springframework.util.ReflectionUtils;

/**
 * The database where Spring Batch keeps its tables. The BatchHarbor tables are there too.
 */
record BatchDatabase(DataSource dataSource, BatchTables tables, BatchHarborTables ownTables) {

	/**
	 * Looks where Spring Batch itself does: first at {@link EnableJdbcJobRepository}, because
	 * Spring Boot leaves everything to it, then at the class that configures Spring Batch. The
	 * settings of Spring Boot are for an application that creates the repository itself.
	 * @param ownPrefix prefix of the BatchHarbor tables, null to derive it from the prefix of
	 * Spring Batch
	 */
	static BatchDatabase find(ConfigurableListableBeanFactory beans, ObjectProvider<DataSource> dataSource,
			ObjectProvider<DataSource> batchDataSource, Environment environment, @Nullable String ownPrefix) {
		EnableJdbcJobRepository repository = findRepositorySettings(beans);
		if (repository != null) {
			String name = resolve(beans, repository.dataSourceRef());
			return create(beans.getBean(name, DataSource.class), resolve(beans, repository.tablePrefix()), ownPrefix);
		}
		JdbcDefaultBatchConfiguration configuration = beans.getBeanProvider(JdbcDefaultBatchConfiguration.class)
			.getIfUnique();
		if (configuration != null) {
			return create(ask(configuration, "getDataSource", DataSource.class),
					ask(configuration, "getTablePrefix", String.class), ownPrefix);
		}
		String prefix = environment.getProperty("spring.batch.jdbc.table-prefix", BatchTables.DEFAULT_PREFIX);
		DataSource found = batchDataSource.getIfAvailable(dataSource::getIfUnique);
		if (found == null) {
			throw new IllegalStateException("BatchHarbor does not know which DataSource has the Spring Batch tables: "
					+ List.of(beans.getBeanNamesForType(DataSource.class)) + ". Add @BatchDataSource to that bean");
		}
		return create(found, prefix, ownPrefix);
	}

	/** For queries that are cancelled after {@code queryTimeout}. */
	DataSource dataSource(Duration queryTimeout) {
		return NetworkTimeoutDataSource.wrap(this.dataSource, queryTimeout);
	}

	private static BatchDatabase create(DataSource dataSource, String prefix, @Nullable String ownPrefix) {
		return new BatchDatabase(dataSource, new BatchTables(prefix),
				(ownPrefix != null) ? new BatchHarborTables(ownPrefix) : BatchHarborTables.nextTo(prefix));
	}

	/** Spring Batch ignores the annotation on a class without {@link EnableBatchProcessing}. */
	private static @Nullable EnableJdbcJobRepository findRepositorySettings(ConfigurableListableBeanFactory beans) {
		for (String name : beans.getBeanNamesForAnnotation(EnableBatchProcessing.class)) {
			EnableJdbcJobRepository settings = beans.findAnnotationOnBean(name, EnableJdbcJobRepository.class);
			if (settings != null) {
				return settings;
			}
		}
		return null;
	}

	/** The methods are protected. The application overrides them, and Spring Boot does the same. */
	private static <T> T ask(JdbcDefaultBatchConfiguration configuration, String method, Class<T> type) {
		Method found = Objects.requireNonNull(ReflectionUtils.findMethod(configuration.getClass(), method));
		ReflectionUtils.makeAccessible(found);
		return type.cast(Objects.requireNonNull(ReflectionUtils.invokeMethod(found, configuration)));
	}

	private static String resolve(ConfigurableListableBeanFactory beans, String value) {
		String resolved = beans.resolveEmbeddedValue(value);
		return (resolved != null) ? resolved : value;
	}

}
