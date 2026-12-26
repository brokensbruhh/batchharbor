package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.time.Clock;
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
import io.github.brokensbruhh.batchharbor.query.BatchTables;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.configuration.JobRegistry;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.batch.jdbc.autoconfigure.BatchDataSource;
import org.springframework.boot.batch.jdbc.autoconfigure.BatchJdbcAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.core.env.Environment;
import org.springframework.util.ClassUtils;

/**
 * Node tracking and job operations. Deliberately does not require a web application: jobs
 * often run on worker nodes without one, and those nodes must send heartbeats too.
 */
@AutoConfiguration(after = BatchJdbcAutoConfiguration.class)
@ConditionalOnBean({ DataSource.class, JobRepository.class, JobOperator.class })
@ConditionalOnProperty(prefix = "batchharbor", name = "enabled", matchIfMissing = true)
@EnableConfigurationProperties(BatchHarborProperties.class)
public class BatchHarborAutoConfiguration {

	@Bean
	@ConditionalOnMissingBean
	DatabaseDialect batchHarborDatabaseDialect(DataSource dataSource,
			@BatchDataSource ObjectProvider<DataSource> batchDataSource) {
		return DatabaseDialect.detect(batchDataSource.getIfAvailable(() -> dataSource));
	}

	@Bean
	@ConditionalOnMissingBean
	NodeRepository batchHarborNodeRepository(DataSource dataSource, DatabaseDialect dialect,
			@BatchDataSource ObjectProvider<DataSource> batchDataSource, BatchHarborProperties properties) {
		DataSource metadata = batchDataSource.getIfAvailable(() -> dataSource);
		if (properties.schema().initialize()) {
			SchemaInitializer.createTables(metadata, dialect);
		}
		return new NodeRepository(metadata, dialect);
	}

	@Bean
	@ConditionalOnMissingBean
	ExecutionQueryRepository batchHarborExecutionQueryRepository(DataSource dataSource, DatabaseDialect dialect,
			@BatchDataSource ObjectProvider<DataSource> batchDataSource, BatchHarborProperties properties,
			Environment environment) {
		ZoneId timeZone = (properties.timeZone() != null) ? properties.timeZone() : ZoneId.systemDefault();
		return new ExecutionQueryRepository(batchDataSource.getIfAvailable(() -> dataSource), dialect,
				tables(environment), timeZone,
				properties.heartbeat().staleAfter(), Clock.systemUTC());
	}

	@Bean
	@ConditionalOnMissingBean
	NodeHeartbeat batchHarborNodeHeartbeat(NodeRepository repository, DataSource dataSource, DatabaseDialect dialect,
			@BatchDataSource ObjectProvider<DataSource> batchDataSource, BatchHarborProperties properties) {
		BatchHarborProperties.Heartbeat settings = properties.heartbeat();
		if (!ClassUtils.isPresent("com.zaxxer.hikari.HikariDataSource", getClass().getClassLoader())) {
			return new NodeHeartbeat(repository, settings.interval());
		}
		DirectHeartbeat fallback = new DirectHeartbeat(batchDataSource.getIfAvailable(() -> dataSource), dialect);
		fallback.checkTimeouts(settings.interval(), settings.staleAfter());
		return new NodeHeartbeat(repository, settings.interval(), fallback);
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
	AuditRepository batchHarborAuditRepository(DataSource dataSource, DatabaseDialect dialect,
			@BatchDataSource ObjectProvider<DataSource> batchDataSource, SecretMasker masker) {
		return new AuditRepository(batchDataSource.getIfAvailable(() -> dataSource), dialect, masker);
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
				audit, jobStarts, heartbeat.nodeId(), properties.heartbeat().staleAfter(),
				properties.actions().poolSize(), listener);
	}

	@Bean
	@ConditionalOnMissingBean
	GracefulStop batchHarborGracefulStop(ActionService actions, JobStarts jobStarts, BatchHarborProperties properties) {
		return new GracefulStop(actions, jobStarts, properties.shutdown().stopJobs(), properties.shutdown().timeout());
	}

	@Bean
	@ConditionalOnMissingBean
	@ConditionalOnProperty(prefix = "batchharbor.cleanup", name = "enabled", matchIfMissing = true)
	NodeCleanup batchHarborNodeCleanup(DataSource dataSource, DatabaseDialect dialect,
			@BatchDataSource ObjectProvider<DataSource> batchDataSource, BatchHarborProperties properties,
			Environment environment) {
		return new NodeCleanup(batchDataSource.getIfAvailable(() -> dataSource), dialect, tables(environment),
				properties.cleanup().retention());
	}

	private static BatchTables tables(Environment environment) {
		return new BatchTables(environment.getProperty("spring.batch.jdbc.table-prefix", BatchTables.DEFAULT_PREFIX));
	}

	private static @Nullable Job findJob(String name, ObjectProvider<JobRegistry> jobRegistry,
			ObjectProvider<Job> jobs) {
		JobRegistry registry = jobRegistry.getIfAvailable();
		Job registered = (registry != null) ? registry.getJob(name) : null;
		return (registered != null) ? registered
				: jobs.stream().filter((job) -> name.equals(job.getName())).findFirst().orElse(null);
	}

}
