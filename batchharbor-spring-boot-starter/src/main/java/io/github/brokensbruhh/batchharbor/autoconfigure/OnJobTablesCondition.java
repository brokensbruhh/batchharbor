package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.lang.reflect.Method;
import java.util.Set;
import java.util.stream.Stream;

import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.batch.core.configuration.support.DefaultBatchConfiguration;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.repository.support.ResourcelessJobRepository;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.config.BeanDefinition;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.condition.ConditionOutcome;
import org.springframework.boot.autoconfigure.condition.SpringBootCondition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.ConfigurationCondition;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.util.ReflectionUtils;

/**
 * Spring Batch can also keep jobs in memory or in MongoDB, and then there are no tables to read.
 * A repository that the application creates itself is assumed to have them.
 */
class OnJobTablesCondition extends SpringBootCondition implements ConfigurationCondition {

	private static final Log logger = LogFactory.getLog(OnJobTablesCondition.class);

	/** What creates a repository without tables. */
	static final Set<String> WITHOUT_TABLES = Set.of(ResourcelessJobRepository.class.getName(),
			DefaultBatchConfiguration.class.getName(),
			"org.springframework.batch.core.repository.support.MongoJobRepositoryFactoryBean",
			"org.springframework.batch.core.configuration.support.MongoDefaultBatchConfiguration");

	@Override
	public ConfigurationPhase getConfigurationPhase() {
		return ConfigurationPhase.REGISTER_BEAN;
	}

	@Override
	public ConditionOutcome getMatchOutcome(ConditionContext context, AnnotatedTypeMetadata metadata) {
		ConfigurableListableBeanFactory beans = context.getBeanFactory();
		String[] repositories = (beans != null) ? beans.getBeanNamesForType(JobRepository.class, true, false)
				: new String[0];
		if (repositories.length == 0
				|| !Stream.of(repositories).allMatch((name) -> isWithoutTables(beans, name))) {
			return ConditionOutcome.match();
		}
		logger.warn("BatchHarbor is off: Spring Batch does not keep jobs in a relational database here. If it should, "
				+ "add @EnableJdbcJobRepository to the class with @EnableBatchProcessing, "
				+ "or extend JdbcDefaultBatchConfiguration");
		return ConditionOutcome.noMatch("Spring Batch does not keep jobs in a relational database");
	}

	private static boolean isWithoutTables(ConfigurableListableBeanFactory beans, String repository) {
		Class<?> type = beans.getType(repository, false);
		Class<?> factory = beans.getType(BeanFactory.FACTORY_BEAN_PREFIX + repository, false);
		return WITHOUT_TABLES.contains(creator(beans, repository))
				|| (type != null && WITHOUT_TABLES.contains(type.getName()))
				|| (factory != null && WITHOUT_TABLES.contains(factory.getName()));
	}

	/** The class of the bean, or the class that declares the method which creates it. */
	private static String creator(ConfigurableListableBeanFactory beans, String repository) {
		if (!beans.containsBeanDefinition(repository)) {
			return "";
		}
		BeanDefinition definition = beans.getMergedBeanDefinition(repository);
		String configuration = definition.getFactoryBeanName();
		if (configuration == null) {
			return String.valueOf(definition.getBeanClassName());
		}
		Class<?> type = beans.getType(configuration, false);
		// null means any parameters: the application may take its DataSource there.
		Method method = (type != null) ? ReflectionUtils.findMethod(type,
				String.valueOf(definition.getFactoryMethodName()), (Class<?>[]) null) : null;
		return (method != null) ? method.getDeclaringClass().getName() : "";
	}

}
