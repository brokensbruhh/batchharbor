package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.util.List;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.node.BatchHarborTables;
import io.github.brokensbruhh.batchharbor.query.BatchTables;
import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.configuration.annotation.EnableBatchProcessing;
import org.springframework.batch.core.configuration.annotation.EnableJdbcJobRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.core.env.Environment;

/**
 * The database where Spring Batch keeps its tables. The BatchHarbor tables are there too.
 */
record BatchDatabase(DataSource dataSource, BatchTables tables, BatchHarborTables ownTables) {

	/**
	 * Looks where Spring Batch itself does: first at {@link EnableJdbcJobRepository}, because
	 * Spring Boot leaves everything to it, then at the settings of Spring Boot.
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
		String prefix = environment.getProperty("spring.batch.jdbc.table-prefix", BatchTables.DEFAULT_PREFIX);
		DataSource found = batchDataSource.getIfAvailable(dataSource::getIfUnique);
		if (found == null) {
			throw new IllegalStateException("BatchHarbor does not know which DataSource has the Spring Batch tables: "
					+ List.of(beans.getBeanNamesForType(DataSource.class)) + ". Add @BatchDataSource to that bean");
		}
		return create(found, prefix, ownPrefix);
	}

	private static BatchDatabase create(DataSource dataSource, String prefix, @Nullable String ownPrefix) {
		return new BatchDatabase(dataSource, new BatchTables(prefix),
				(ownPrefix != null) ? new BatchHarborTables(ownPrefix) : BatchHarborTables.nextTo(prefix));
	}

	private static @Nullable EnableJdbcJobRepository findRepositorySettings(ConfigurableListableBeanFactory beans) {
		for (String name : beans.getBeanNamesForAnnotation(EnableBatchProcessing.class)) {
			EnableJdbcJobRepository settings = beans.findAnnotationOnBean(name, EnableJdbcJobRepository.class);
			if (settings != null) {
				return settings;
			}
		}
		return null;
	}

	private static String resolve(ConfigurableListableBeanFactory beans, String value) {
		String resolved = beans.resolveEmbeddedValue(value);
		return (resolved != null) ? resolved : value;
	}

}
