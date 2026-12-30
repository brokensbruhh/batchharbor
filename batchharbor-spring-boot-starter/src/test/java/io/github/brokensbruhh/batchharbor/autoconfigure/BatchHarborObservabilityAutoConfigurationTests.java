package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.function.IntSupplier;

import javax.sql.DataSource;

import io.github.brokensbruhh.batchharbor.action.ActionRecord;
import io.github.brokensbruhh.batchharbor.action.ActionRequest;
import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.ActionStatus;
import io.github.brokensbruhh.batchharbor.action.ActionType;
import io.github.brokensbruhh.batchharbor.action.AuditRepository;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeLiveness;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.observability.BatchHarborHealthIndicator;
import io.github.brokensbruhh.batchharbor.observability.BatchHarborMetrics;
import io.github.brokensbruhh.batchharbor.query.ExecutionDetails;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import io.github.brokensbruhh.batchharbor.web.LiveFeed;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.health.contributor.Health;
import org.springframework.boot.health.contributor.Status;
import org.springframework.boot.test.context.FilteredClassLoader;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class BatchHarborObservabilityAutoConfigurationTests {

	private static final Instant NOW = Instant.parse("2026-12-22T12:00:00Z");

	private final ApplicationContextRunner runner = new ApplicationContextRunner()
		.withConfiguration(AutoConfigurations.of(BatchHarborAutoConfiguration.class,
				BatchHarborObservabilityAutoConfiguration.class))
		.withBean(DataSource.class, BatchHarborObservabilityAutoConfigurationTests::database)
		.withBean(JobRepository.class, () -> mock(JobRepository.class))
		.withBean(JobOperator.class, () -> mock(JobOperator.class))
		.withBean(NodeRepository.class, () -> mock(NodeRepository.class));

	private static DataSource database() {
		try {
			DataSource dataSource = mock(DataSource.class, RETURNS_DEEP_STUBS);
			given(dataSource.getConnection().getMetaData().getDatabaseProductName()).willReturn("PostgreSQL");
			return dataSource;
		}
		catch (SQLException ex) {
			throw new IllegalStateException(ex);
		}
	}

	@Test
	void registersMetricsAndRecordsActionsWithoutDoubleCountingReplay() throws Exception {
		ExecutionQueryRepository queries = mock(ExecutionQueryRepository.class);
		NodeRepository nodes = mock(NodeRepository.class);
		AuditRepository audit = mock(AuditRepository.class);
		JobRepository jobRepository = mock(JobRepository.class);
		JobOperator jobOperator = mock(JobOperator.class);
		LiveFeed liveFeed = mock(LiveFeed.class);

		given(queries.countStuck()).willReturn(2L);
		given(nodes.countLiveNodes(any())).willReturn(3L);
		given(liveFeed.openStreams()).willReturn(4);

		ExecutionDetails details = mock(ExecutionDetails.class, RETURNS_DEEP_STUBS);
		ExecutionSummary summary = mock(ExecutionSummary.class);
		given(summary.id()).willReturn(1L);
		given(summary.jobName()).willReturn("job");
		given(details.status()).willReturn(BatchStatus.STARTED);
		given(details.summary()).willReturn(summary);
		given(details.attempts()).willReturn(List.of(summary));
		given(queries.findExecution(1L)).willReturn(Optional.of(details));
		given(nodes.liveness(1L, Duration.ofSeconds(60))).willReturn(NodeLiveness.ALIVE);
		given(jobRepository.getJobExecution(1L))
			.willReturn(new JobExecution(1L, new JobInstance(1L, "job"), new JobParameters()));
		ActionRecord succeeded = new ActionRecord(1L, "key-1", 1L, ActionType.STOP, ActionStatus.SUCCEEDED, "op",
				"node-1", null, null, null, null, NOW, NOW);
		given(audit.find("key-1")).willReturn(Optional.empty(), Optional.of(succeeded), Optional.of(succeeded));

		Job job = mock(Job.class);
		given(job.getName()).willReturn("job");
		given(job.isRestartable()).willReturn(true);

		new ApplicationContextRunner()
			.withConfiguration(AutoConfigurations.of(BatchHarborAutoConfiguration.class,
					BatchHarborObservabilityAutoConfiguration.class))
			.withBean(DataSource.class, BatchHarborObservabilityAutoConfigurationTests::database)
			.withBean(JobRepository.class, () -> jobRepository)
			.withBean(JobOperator.class, () -> jobOperator)
			.withBean(Job.class, () -> job)
			.withBean(ExecutionQueryRepository.class, () -> queries)
			.withBean(NodeRepository.class, () -> nodes)
			.withBean(AuditRepository.class, () -> audit)
			.withBean(LiveFeed.class, () -> liveFeed)
			.run((context) -> {
				assertThat(context).hasSingleBean(BatchHarborMetrics.class)
					.hasSingleBean(BatchHarborHealthIndicator.class);
				SimpleMeterRegistry registry = new SimpleMeterRegistry();
				context.getBean(BatchHarborMetrics.class).bindTo(registry);

				Gauge stuck = registry.find("batchharbor.executions.stuck").gauge();
				Gauge alive = registry.find("batchharbor.nodes.alive").gauge();
				Gauge streams = registry.find("batchharbor.live.streams").gauge();
				assertThat(stuck).isNotNull();
				assertThat(alive).isNotNull();
				assertThat(streams).isNotNull();
				assertThat(stuck.value()).isEqualTo(2.0);
				assertThat(alive.value()).isEqualTo(3.0);
				assertThat(streams.value()).isEqualTo(4.0);
				// Second scrape within 5s uses the cached DB snapshot.
				assertThat(stuck.value()).isEqualTo(2.0);
				verify(queries, times(1)).countStuck();
				verify(nodes, times(1)).countLiveNodes(any());

				ActionService actions = context.getBean(ActionService.class);
				ActionRequest request = new ActionRequest("key-1", 1L, ActionType.STOP, "op", null, null);
				actions.execute(request);
				actions.execute(request);

				Counter counter = registry.find("batchharbor.actions")
					.tag("type", "stop")
					.tag("outcome", "succeeded")
					.counter();
				Timer timer = registry.find("batchharbor.actions.duration")
					.tag("type", "stop")
					.tag("outcome", "succeeded")
					.timer();
				assertThat(counter).isNotNull();
				assertThat(counter.count()).isEqualTo(1.0);
				assertThat(timer).isNotNull();
				assertThat(timer.count()).isEqualTo(1L);
			});
	}

	@Test
	void metricsReturnNaNWhenDatabaseFails() {
		ExecutionQueryRepository queries = mock(ExecutionQueryRepository.class);
		NodeRepository nodes = mock(NodeRepository.class);
		given(queries.countStuck()).willThrow(new IllegalStateException("db down"));
		given(nodes.countLiveNodes(any())).willThrow(new IllegalStateException("db down"));

		SimpleMeterRegistry registry = new SimpleMeterRegistry();
		BatchHarborMetrics metrics = new BatchHarborMetrics(queries, nodes, null, mock(NodeHeartbeat.class));
		metrics.bindTo(registry);

		assertThat(registry.find("batchharbor.executions.stuck").gauge().value()).isNaN();
		assertThat(registry.find("batchharbor.nodes.alive").gauge().value()).isNaN();
		assertThat(registry.find("batchharbor.live.streams").gauge()).isNull();
	}

	@Test
	void healthIndicatorReportsUpWhenHealthyEvenWithStuckJobs() {
		NodeHeartbeat heartbeat = mock(NodeHeartbeat.class);
		NodeRepository nodes = mock(NodeRepository.class);
		ExecutionQueryRepository queries = mock(ExecutionQueryRepository.class);
		given(heartbeat.nodeId()).willReturn("node-1");
		given(heartbeat.isRunning()).willReturn(true);
		given(heartbeat.staleAfter()).willReturn(Duration.ofSeconds(60));
		given(heartbeat.allowedSilence()).willReturn(Duration.ofSeconds(90));
		given(heartbeat.lastBeatAt()).willReturn(NOW.minusSeconds(10));
		given(nodes.countLiveNodes(Duration.ofSeconds(90))).willReturn(2L);
		given(queries.countStuck()).willReturn(3L);

		BatchHarborHealthIndicator indicator = new BatchHarborHealthIndicator(heartbeat, nodes, queries,
				Clock.fixed(NOW, ZoneOffset.UTC));
		Health health = indicator.health();

		assertThat(health.getStatus()).isEqualTo(Status.UP);
		assertThat(health.getDetails()).containsEntry("nodeId", "node-1")
			.containsEntry("lastHeartbeatAt", NOW.minusSeconds(10).toString())
			.containsEntry("liveNodes", 2L)
			.containsEntry("stuckExecutions", 3L);
	}

	@Test
	void healthIndicatorReportsDownWhenHeartbeatIsStaleOrDatabaseFails() {
		NodeHeartbeat heartbeat = mock(NodeHeartbeat.class);
		NodeRepository nodes = mock(NodeRepository.class);
		ExecutionQueryRepository queries = mock(ExecutionQueryRepository.class);
		given(heartbeat.nodeId()).willReturn("node-1");
		given(heartbeat.isRunning()).willReturn(true);
		given(heartbeat.staleAfter()).willReturn(Duration.ofSeconds(60));
		given(heartbeat.allowedSilence()).willReturn(Duration.ofSeconds(90));
		given(heartbeat.lastBeatAt()).willReturn(NOW.minusSeconds(120));
		given(heartbeat.lastError()).willReturn("connection timeout");
		given(nodes.countLiveNodes(Duration.ofSeconds(90))).willReturn(1L);
		given(queries.countStuck()).willReturn(0L);

		BatchHarborHealthIndicator indicator = new BatchHarborHealthIndicator(heartbeat, nodes, queries,
				Clock.fixed(NOW, ZoneOffset.UTC));
		Health stale = indicator.health();
		assertThat(stale.getStatus()).isEqualTo(Status.DOWN);
		assertThat(stale.getDetails()).containsEntry("error", "Heartbeat is stale")
			.containsEntry("heartbeatError", "connection timeout");

		given(heartbeat.lastBeatAt()).willReturn(NOW.minusSeconds(5));
		given(nodes.countLiveNodes(Duration.ofSeconds(90))).willThrow(new IllegalStateException("db down"));
		// The first one remembers its answer for two seconds.
		Health dbDown = new BatchHarborHealthIndicator(heartbeat, nodes, queries, Clock.fixed(NOW, ZoneOffset.UTC))
			.health();
		assertThat(dbDown.getStatus()).isEqualTo(Status.DOWN);
		assertThat(dbDown.getDetails()).containsKey("error")
			.containsEntry("heartbeatError", "connection timeout");
	}

	@Test
	void skipsObservabilityWhenOptionalDependenciesAreMissing() {
		this.runner.withClassLoader(new FilteredClassLoader("io.micrometer", "org.springframework.boot.health"))
			.run((context) -> assertThat(context).hasNotFailed()
				.hasSingleBean(ExecutionQueryRepository.class)
				.hasSingleBean(ActionService.class)
				.doesNotHaveBean("batchHarborMetrics")
				.doesNotHaveBean("batchHarborHealthIndicator"));
		this.runner.withClassLoader(new FilteredClassLoader("io.micrometer"))
			.run((context) -> assertThat(context).hasNotFailed()
				.doesNotHaveBean("batchHarborMetrics")
				.hasSingleBean(BatchHarborHealthIndicator.class));
		this.runner.withClassLoader(new FilteredClassLoader("org.springframework.boot.health"))
			.run((context) -> assertThat(context).hasNotFailed()
				.hasSingleBean(BatchHarborMetrics.class)
				.doesNotHaveBean("batchHarborHealthIndicator"));
		this.runner.withClassLoader(new FilteredClassLoader("org.springframework.web", "jakarta.servlet"))
			.run((context) -> assertThat(context).hasNotFailed()
				.hasSingleBean(BatchHarborMetrics.class)
				.doesNotHaveBean("batchHarborOpenStreams")
				.hasSingleBean(BatchHarborHealthIndicator.class));
	}

	@ParameterizedTest
	@ValueSource(strings = { "management.health.batchharbor.enabled=false", "management.health.defaults.enabled=false" })
	void healthCheckCanBeTurnedOff(String property) {
		this.runner.run((context) -> assertThat(context).hasSingleBean(BatchHarborHealthIndicator.class));
		this.runner.withPropertyValues(property)
			.run((context) -> assertThat(context).hasNotFailed()
				.doesNotHaveBean(BatchHarborHealthIndicator.class)
				.hasSingleBean(BatchHarborMetrics.class));
	}

	@Test
	void hostApplicationCanInjectItsOwnIntSupplier() {
		this.runner.withBean(LiveFeed.class, () -> mock(LiveFeed.class))
			.withUserConfiguration(HostConfiguration.class)
			.run((context) -> assertThat(context).hasNotFailed()
				.hasBean("batchHarborOpenStreams")
				.hasSingleBean(IntSupplier.class)
				.getBean("hostValue")
				.isEqualTo(7));
	}

	@Configuration(proxyBeanMethods = false)
	static class HostConfiguration {

		@Bean
		IntSupplier hostSupplier() {
			return () -> 7;
		}

		@Bean
		Integer hostValue(ObjectProvider<IntSupplier> supplier) {
			return supplier.getObject().getAsInt();
		}

	}

}
