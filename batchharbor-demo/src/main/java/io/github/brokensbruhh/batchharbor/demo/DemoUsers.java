package io.github.brokensbruhh.batchharbor.demo;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;

/**
 * Two demo users whose passwords equal their names. Never do this in a real application.
 */
@Configuration
@ConditionalOnWebApplication
class DemoUsers {

	@Bean
	UserDetailsService demoUserDetails() {
		return new InMemoryUserDetailsManager(
				User.withUsername("viewer").password("{noop}viewer").roles("BATCHHARBOR_VIEWER").build(),
				User.withUsername("operator").password("{noop}operator").roles("BATCHHARBOR_OPERATOR").build());
	}

}
