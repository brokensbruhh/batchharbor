package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.time.Clock;
import java.time.Duration;

import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.AuditRepository;
import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.web.ActionApi;
import io.github.brokensbruhh.batchharbor.web.ConsoleAccess;
import io.github.brokensbruhh.batchharbor.web.ConsoleApi;
import io.github.brokensbruhh.batchharbor.web.ConsoleUi;
import io.github.brokensbruhh.batchharbor.web.LiveFeed;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.beans.factory.BeanFactory;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.ServerResponse;

/**
 * The console itself. Only in servlet web applications.
 */
@AutoConfiguration(after = BatchHarborAutoConfiguration.class)
@ConditionalOnWebApplication(type = ConditionalOnWebApplication.Type.SERVLET)
@ConditionalOnClass(RouterFunction.class)
@ConditionalOnBean(ExecutionQueryRepository.class)
public class BatchHarborWebAutoConfiguration {

	private static final Log logger = LogFactory.getLog(BatchHarborWebAutoConfiguration.class);

	@Bean
	@ConditionalOnMissingBean
	SecretMasker batchHarborSecretMasker(BatchHarborProperties properties) {
		return new SecretMasker(properties.masking().additionalKeys());
	}

	@Bean
	LiveFeed batchHarborLiveFeed(ExecutionQueryRepository queries) {
		Clock clock = Clock.systemUTC();
		return new LiveFeed(() -> queries.findDashboard(clock.instant().minus(Duration.ofHours(24))), clock);
	}

	@Bean
	RouterFunction<ServerResponse> batchHarborRoutes(ExecutionQueryRepository queries, SecretMasker masker,
			ActionService actions, AuditRepository audit, LiveFeed live, BatchHarborProperties properties, BeanFactory beanFactory) {
		boolean secured = beanFactory.containsBean("springSecurityFilterChain");
		if (!secured) {
			logger.warn("BatchHarbor is available at " + properties.path()
					+ " to anyone who can reach this application: Spring Security is not configured");
		}
		ConsoleAccess access = new ConsoleAccess(secured, properties.viewerRole(), properties.actions().role(),
				disabledReason(properties, secured));
		return new ConsoleApi(queries, masker, new ActionApi(actions, audit, queries, access), live, access,
				Clock.systemUTC())
			.routes(properties.path())
			.and(new ConsoleUi().routes(properties.path()));
	}

	private static @Nullable String disabledReason(BatchHarborProperties properties, boolean secured) {
		if (!properties.actions().enabled()) {
			return "Actions are turned off. Set batchharbor.actions.enabled=true to turn them on";
		}
		if (!secured) {
			logger.error("batchharbor.actions.enabled is ignored: actions require Spring Security");
			return "Actions are turned off, because Spring Security is not configured";
		}
		return null;
	}

}
