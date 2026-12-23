package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.time.Clock;
import java.util.function.IntSupplier;

import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.observability.BatchHarborHealthIndicator;
import io.github.brokensbruhh.batchharbor.observability.BatchHarborMetrics;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.web.LiveFeed;
import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.health.contributor.HealthIndicator;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.function.RouterFunction;

/**
 * Optional Micrometer metrics and Spring Boot health indicator.
 */
@AutoConfiguration(after = { BatchHarborAutoConfiguration.class, BatchHarborWebAutoConfiguration.class })
@ConditionalOnBean(ExecutionQueryRepository.class)
@ConditionalOnProperty(prefix = "batchharbor", name = "enabled", matchIfMissing = true)
public class BatchHarborObservabilityAutoConfiguration {

	@Configuration(proxyBeanMethods = false)
	@ConditionalOnClass(MeterRegistry.class)
	static class MetricsConfiguration {

		@Bean
		@ConditionalOnMissingBean
		BatchHarborMetrics batchHarborMetrics(ExecutionQueryRepository queries, NodeRepository nodes,
				@Qualifier("batchHarborOpenStreams") ObjectProvider<IntSupplier> openStreams,
				BatchHarborProperties properties) {
			return new BatchHarborMetrics(queries, nodes, openStreams.getIfAvailable(),
					properties.heartbeat().staleAfter(), Clock.systemUTC());
		}

	}

	@Configuration(proxyBeanMethods = false)
	@ConditionalOnClass({ MeterRegistry.class, RouterFunction.class })
	@ConditionalOnBean(LiveFeed.class)
	static class WebMetricsConfiguration {

		// Only by qualifier, so that it never competes with an IntSupplier of the host application.
		@Bean(defaultCandidate = false)
		IntSupplier batchHarborOpenStreams(LiveFeed liveFeed) {
			return liveFeed::openStreams;
		}

	}

	@Configuration(proxyBeanMethods = false)
	@ConditionalOnClass(HealthIndicator.class)
	static class HealthConfiguration {

		@Bean
		@ConditionalOnMissingBean(name = "batchHarborHealthIndicator")
		BatchHarborHealthIndicator batchHarborHealthIndicator(NodeHeartbeat heartbeat, NodeRepository nodes,
				ExecutionQueryRepository queries, BatchHarborProperties properties) {
			return new BatchHarborHealthIndicator(heartbeat, nodes, queries, properties.heartbeat().staleAfter(),
					Clock.systemUTC());
		}

	}

}
