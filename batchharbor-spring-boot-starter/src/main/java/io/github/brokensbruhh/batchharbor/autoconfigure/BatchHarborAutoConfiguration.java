package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.time.Clock;
import java.time.Duration;
import java.time.ZoneId;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.AuditRepository;
import io.github.brokensbruhh.batchharbor.action.GracefulStop;
import io.github.brokensbruhh.batchharbor.cleanup.NodeCleanup;
import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import io.github.brokensbruhh.batchharbor.node.DatabaseDialect;
import io.github.brokensbruhh.batchharbor.node.JobEndWatch;
import io.github.brokensbruhh.batchharbor.node.JobStarts;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.node.NodeTrackingListener;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.configuration.JobRegistry;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.batch.autoconfigure.BatchAutoConfiguration;
import org.springframework.boot.batch.jdbc.autoconfigure.BatchDataSource;
import org.springframework.boot.batch.jdbc.autoconfigure.BatchJdbcAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.DependsOn;
import org.springframework.context.annotation.Lazy;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;

/**
 * Node tracking and job operations. Deliberately does not require a web application: jobs
 * often run on worker nodes without one, and those nodes must send heartbeats too.
 */
@AutoConfiguration(after = { BatchAutoConfiguration.class, BatchJdbcAutoConfiguration.class })
@ConditionalOnBean({ DataSource.class, JobRepository.class, JobOperator.class })
@ConditionalOnProperty(prefix = "batchharbor", name = "enabled", matchIfMissing = true)
@Conditional(OnJobTablesCondition.class)
@EnableConfigurationProperties(BatchHarborProperties.class)
public class BatchHarborAutoConfiguration {

	@Bean
	BatchDatabase batchHarborBatchDatabase(ConfigurableListableBeanFactory beans, ObjectProvider<DataSource> dataSource,
			@BatchDataSource ObjectProvider<DataSource> batchDataSource, Environment environment,
			BatchHarborProperties properties) {
		return BatchDatabase.find(beans, dataSource, batchDataSource, environment, properties.schema().tablePrefix());
	}

	@Bean
	@ConditionalOnMissingBean
	DatabaseDialect batchHarborDatabaseDialect(BatchDatabase database) {
		return DatabaseDialect.detect(database.dataSource());
	}

	/**
	 * A separate bean, because the application may replace any of those that use the tables. Never
	 * lazy: if they are replaced, nobody asks for this one.
	 */
	@Bean
	@Lazy(false)
	SchemaInitializer batchHarborSchemaInitializer(BatchDatabase database, DatabaseDialect dialect,
			BatchHarborProperties properties) {
		SchemaInitializer schema = new SchemaInitializer(database.dataSource(), dialect, database.ownTables());
		if (properties.schema().initialize()) {
			schema.createTables();
		}
		return schema;
	}

	@Bean
	@DependsOn("batchHarborSchemaInitializer")
	@ConditionalOnMissingBean
	NodeRepository batchHarborNodeRepository(BatchDatabase database, DatabaseDialect dialect,
			BatchHarborProperties properties) {
		Duration queryTimeout = properties.heartbeat().queryTimeout();
		return new NodeRepository(database.dataSource(queryTimeout), dialect, database.ownTables(), queryTimeout);
	}

	@Bean
	@ConditionalOnMissingBean
	ExecutionQueryRepository batchHarborExecutionQueryRepository(BatchDatabase database, DatabaseDialect dialect,
			NodeHeartbeat heartbeat, BatchHarborProperties properties) {
		ZoneId timeZone = (properties.timeZone() != null) ? properties.timeZone() : ZoneId.systemDefault();
		return new ExecutionQueryRepository(database.dataSource(ExecutionQueryRepository.QUERY_TIMEOUT), dialect,
				database.tables(), database.ownTables(), timeZone, heartbeat, Clock.systemUTC());
	}

	@Bean
	@ConditionalOnMissingBean
	NodeHeartbeat batchHarborNodeHeartbeat(NodeRepository repository, BatchDatabase database, DatabaseDialect dialect,
			BatchHarborProperties properties) {
		BatchHarborProperties.Heartbeat settings = properties.heartbeat();
		if (!ClassUtils.isPresent("com.zaxxer.hikari.HikariDataSource", getClass().getClassLoader())) {
			return new NodeHeartbeat(repository, settings.interval(), settings.staleAfter());
		}
		DirectHeartbeat fallback = new DirectHeartbeat(database.dataSource(), dialect, database.ownTables(),
				settings.queryTimeout());
		fallback.checkTimeouts(settings.interval(), settings.staleAfter());
		return new NodeHeartbeat(repository, settings.interval(), settings.staleAfter(), fallback);
	}

	@Bean
	@ConditionalOnMissingBean
	SecretMasker batchHarborSecretMasker(BatchHarborProperties properties) {
		return new SecretMasker(properties.masking().additionalKeys());
	}

	@Bean
	@ConditionalOnMissingBean
	NodeTrackingListener batchHarborNodeTrackingListener(NodeRepository repository, NodeHeartbeat heartbeat,
			JobStarts jobStarts, SecretMasker masker) {
		return new NodeTrackingListener(repository, heartbeat, jobStarts, masker);
	}

	@Bean
	@ConditionalOnMissingBean
	JobEndWatch batchHarborJobEndWatch(NodeTrackingListener listener, BatchHarborProperties properties) {
		return new JobEndWatch(listener, properties.heartbeat().interval(), properties.heartbeat().staleAfter());
	}

	@Bean
	@ConditionalOnMissingBean
	JobStarts batchHarborJobStarts() {
		return new JobStarts();
	}

	@Bean
	static NodeTrackingPostProcessor batchHarborNodeTrackingPostProcessor(
			ObjectProvider<NodeTrackingListener> listener) {
		return new NodeTrackingPostProcessor(listener);
	}

	@Bean
	@ConditionalOnMissingBean
	AuditRepository batchHarborAuditRepository(BatchDatabase database, DatabaseDialect dialect, SecretMasker masker) {
		return new AuditRepository(database.dataSource(ExecutionQueryRepository.QUERY_TIMEOUT), dialect,
				database.ownTables(), masker);
	}

	@Bean
	@ConditionalOnMissingBean
	ActionService batchHarborActionService(JobRepository jobRepository, JobOperator jobOperator,
			ObjectProvider<JobRegistry> jobRegistry, ObjectProvider<Job> jobs, ExecutionQueryRepository queries,
			NodeRepository nodes, AuditRepository audit, JobStarts jobStarts, NodeHeartbeat heartbeat,
			BatchHarborProperties properties, ObjectProvider<ActionService.ActionListener> listeners) {
		ActionService.ActionListener listener = (type, outcome, duration) -> listeners
			.forEach((it) -> it.onAction(type, outcome, duration));
		return new ActionService(jobRepository, jobOperator, (name) -> findJob(name, jobRegistry, jobs), queries, nodes,
				audit, jobStarts, heartbeat, properties.actions().poolSize(), listener);
	}

	@Bean
	@ConditionalOnMissingBean
	GracefulStop batchHarborGracefulStop(ActionService actions, JobStarts jobStarts, BatchHarborProperties properties) {
		return new GracefulStop(actions, jobStarts, properties.shutdown().stopJobs(), properties.shutdown().timeout());
	}

	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnProperty(prefix = "batchharbor.cleanup", name = "enabled", matchIfMissing = true)
	NodeCleanup batchHarborNodeCleanup(BatchDatabase database, DatabaseDialect dialect, BatchHarborProperties properties) {
		return new NodeCleanup(database.dataSource(NodeCleanup.QUERY_TIMEOUT), dialect, database.tables(),
				database.ownTables(), properties.cleanup().retention());
	}

	private static @Nullable Job findJob(String name, ObjectProvider<JobRegistry> jobRegistry,
			ObjectProvider<Job> jobs) {
		JobRegistry registry = jobRegistry.getIfAvailable();
		Job registered = (registry != null) ? registry.getJob(name) : null;
		return (registered != null) ? registered
				: jobs.stream().filter((job) -> name.equals(job.getName())).findFirst().orElse(null);
	}

}
