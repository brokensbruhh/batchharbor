package io.github.brokensbruhh.batchharbor.web;

import org.junit.jupiter.api.Test;

import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.web.SecurityFilterChain;

import static org.assertj.core.api.Assertions.assertThat;

/** An application that has Spring Security, but forgot to protect the console. */
class OpenSecurityConsoleTests extends AbstractConsoleTests {

	private final ConsoleClient anonymous;

	OpenSecurityConsoleTests(@LocalServerPort int port) {
		this.anonymous = new ConsoleClient(port, "/batchharbor/api");
	}

	@Test
	void consoleProtectsItself() throws Exception {
		PlainApplicationConsoleTests.assertProblem(this.anonymous.get("/executions"), 403);
		PlainApplicationConsoleTests.assertProblem(this.anonymous.get("/audit"), 403);
		assertThat(this.anonymous.json("/session").get("user").isNull()).isTrue();
	}

	@Configuration
	@EnableAutoConfiguration
	@Import(TestJobs.class)
	static class OpenApplication {

		@Bean
		SecurityFilterChain everybodyIsWelcome(HttpSecurity http) throws Exception {
			return http.authorizeHttpRequests((requests) -> requests.anyRequest().permitAll()).build();
		}

	}

}
