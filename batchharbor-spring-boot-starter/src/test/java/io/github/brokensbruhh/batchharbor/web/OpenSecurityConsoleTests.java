package io.github.brokensbruhh.batchharbor.web;

import java.net.http.HttpResponse;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.test.context.TestPropertySource;
import org.springframework.web.servlet.config.annotation.CorsRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import static org.assertj.core.api.Assertions.assertThat;

/** An application that has Spring Security with its own roles, but lets everybody in and turns its protection off. */
@TestPropertySource(properties = { "batchharbor.actions.enabled=true", "batchharbor.viewer-role=SUPPORT",
		"batchharbor.actions.role=ONCALL" })
class OpenSecurityConsoleTests extends AbstractConsoleTests {

	private final ConsoleClient anonymous;

	OpenSecurityConsoleTests(@LocalServerPort int port) {
		this.anonymous = new ConsoleClient(port, "/batchharbor/api");
	}

	@Test
	void consoleProtectsItself() throws Exception {
		HttpResponse<String> executions = this.anonymous.get("/executions");
		PlainApplicationConsoleTests.assertProblem(executions, 403);
		PlainApplicationConsoleTests.assertProblem(this.anonymous.get("/audit"), 403);
		HttpResponse<String> session = this.anonymous.get("/session");
		assertThat(ConsoleClient.parse(session).get("user").isNull()).isTrue();
		assertThat(ConsoleClient.parse(session).get("canAct").asBoolean()).isFalse();
		assertThat(executions.body() + session.body()).as("the roles are not for strangers")
			.doesNotContain("SUPPORT", "ONCALL")
			.contains("Sign in");
	}

	@Test
	void onlyAnOperatorCanAct() throws Exception {
		for (String user : new String[] { "viewer", "stranger" }) {
			PlainApplicationConsoleTests
				.assertProblem(restart(this.anonymous.as(user), 1, "https://app.example", "same-origin"), 403);
		}
		PlainApplicationConsoleTests.assertProblem(restart(this.anonymous, 1, "https://app.example", "same-origin"),
				403);
	}

	@Test
	void takesTheNamesOfTheRolesFromTheSettings() throws Exception {
		ConsoleClient viewer = this.anonymous.as("viewer");
		assertThat(viewer.get("/executions").statusCode()).isEqualTo(200);
		assertThat(viewer.json("/session").get("denial").asString()).isEqualTo("Actions require the role ONCALL");
		assertThat(this.anonymous.as("operator").json("/session").get("canAct").asBoolean()).isTrue();
		PlainApplicationConsoleTests.assertProblem(this.anonymous.as("stranger").get("/executions"), 403);
	}

	/** An operator has signed in and opened a page of another site in the same browser. */
	@ParameterizedTest
	@ValueSource(strings = { "cross-site", "same-site", "Cross-Site", "same-origin, cross-site" })
	void actionsFromOtherSitesAreRejected(String site) throws Exception {
		ConsoleClient operator = this.anonymous.as("operator");
		long failed = run(this.leaking,
				new JobParametersBuilder().addString("id", UUID.randomUUID().toString()).toJobParameters())
			.getId();
		assertThat(operator
			.send("OPTIONS", "/executions/" + failed + "/actions", "", "Origin", "https://other.example",
					"Access-Control-Request-Method", "POST", "Access-Control-Request-Headers", "idempotency-key")
			.statusCode()).as("the application lets other sites send any request").isEqualTo(200);

		PlainApplicationConsoleTests.assertProblem(restart(operator, failed, "https://other.example", site), 403);

		assertThat(operator.json("/audit?execution=" + failed).get("items")).isEmpty();
		assertThat(restart(operator, failed, "https://app.example", "same-origin").statusCode()).isEqualTo(200);
	}

	private static HttpResponse<String> restart(ConsoleClient client, long id, String origin, String site)
			throws Exception {
		return client.send("POST", "/executions/" + id + "/actions", "{\"type\": \"RESTART\"}", "Idempotency-Key",
				UUID.randomUUID().toString(), "Origin", origin, "Sec-Fetch-Site", site);
	}

	@Configuration
	@EnableAutoConfiguration
	@Import(TestJobs.class)
	static class OpenApplication {

		@Bean
		SecurityFilterChain everybodyIsWelcome(HttpSecurity http) throws Exception {
			return http.authorizeHttpRequests((requests) -> requests.anyRequest().permitAll())
				.csrf((csrf) -> csrf.disable())
				.cors(Customizer.withDefaults())
				.httpBasic(Customizer.withDefaults())
				.build();
		}

		@Bean
		WebMvcConfigurer everySiteIsWelcome() {
			return new WebMvcConfigurer() {

				@Override
				public void addCorsMappings(CorsRegistry registry) {
					registry.addMapping("/**").allowedOriginPatterns("*").allowCredentials(true);
				}

			};
		}

		@Bean
		UserDetailsService users() {
			return new InMemoryUserDetailsManager(
					User.withUsername("operator").password("{noop}operator").roles("ONCALL").build(),
					User.withUsername("viewer").password("{noop}viewer").roles("SUPPORT").build(),
					User.withUsername("stranger").password("{noop}stranger").roles("BATCHHARBOR_OPERATOR").build());
		}

	}

}
