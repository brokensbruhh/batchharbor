package io.github.brokensbruhh.batchharbor.web;

import java.net.http.HttpResponse;
import java.util.UUID;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.provisioning.InMemoryUserDetailsManager;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** An application with Spring Security as Spring Boot configures it, CSRF protection included. */
@TestPropertySource(properties = "batchharbor.actions.enabled=true")
class SecuredApplicationConsoleTests extends AbstractConsoleTests {

	private final ConsoleClient anonymous;

	private final ConsoleClient viewer;

	private final ConsoleClient operator;

	private long failed;

	SecuredApplicationConsoleTests(@LocalServerPort int port) {
		this.anonymous = new ConsoleClient(port, "/batchharbor/api");
		this.viewer = this.anonymous.as("viewer");
		this.operator = this.anonymous.as("operator");
	}

	@BeforeEach
	void failAJob() throws Exception {
		this.failed = run(this.leaking,
				new JobParametersBuilder().addString("id", UUID.randomUUID().toString()).toJobParameters())
			.getId();
	}

	private HttpResponse<String> act(ConsoleClient client, String key, String body) throws Exception {
		JsonNode csrf = client.json("/session").get("csrf");
		return client.send("POST", "/executions/" + this.failed + "/actions", body, "Idempotency-Key", key,
				csrf.get("headerName").asString(), csrf.get("token").asString());
	}

	private static String key() {
		return UUID.randomUUID().toString();
	}

	private JsonNode allowedAction(ConsoleClient client, String type) throws Exception {
		return client.json("/executions/" + this.failed)
			.get("allowedActions")
			.valueStream()
			.filter((it) -> it.get("type").asString().equals(type))
			.findFirst()
			.orElseThrow();
	}

	@Test
	void operatorRestartsAndTheJournalRemembersIt() throws Exception {
		assertThat(allowedAction(this.operator, "RESTART").get("allowed").asBoolean()).isTrue();
		String key = key();
		String body = "{\"type\": \"RESTART\", \"reason\": \"bank is back\"}";

		HttpResponse<String> response = act(this.operator, key, body);

		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		JsonNode action = ConsoleClient.parse(response);
		assertThat(action.get("status").asString()).isEqualTo("SUCCEEDED");
		assertThat(action.get("newExecutionId").asLong()).isGreaterThan(this.failed);
		assertThat(act(this.operator, key, body).body()).as("the second click").isEqualTo(response.body());
		assertThat(this.viewer.json("/actions/" + key)).isEqualTo(action);
		JsonNode page = this.viewer.json("/audit?execution=" + this.failed);
		assertThat(page.get("jobNames").get(String.valueOf(this.failed)).asString()).isEqualTo("leaking");
		JsonNode journal = page.get("items");
		assertThat(journal).hasSize(1);
		assertThat(journal.get(0).get("user").asString()).isEqualTo("operator");
		assertThat(journal.get(0).get("reason").asString()).isEqualTo("bank is back");

		HttpResponse<String> again = act(this.operator, key(), body);
		PlainApplicationConsoleTests.assertProblem(again, 409);
		assertThat(ConsoleClient.parse(again).get("code").asString()).isEqualTo("rejected");
		assertThat(allowedAction(this.operator, "RESTART").get("reason").asString()).contains("already been restarted");
	}

	@Test
	void hidesSecretsInSavedReason(@Autowired JdbcTemplate jdbc) throws Exception {
		String key = key();
		String body = "{\"type\": \"RESTART\", \"reason\": \"retry with password=hunter2 and Bearer eyJhbGciOi.J9-x_y\"}";

		HttpResponse<String> response = act(this.operator, key, body);

		assertThat(response.statusCode()).as(response.body()).isEqualTo(200);
		assertThat(response.body()).doesNotContain("hunter2", "eyJhbGciOi.J9-x_y");

		String stored = jdbc.queryForObject("SELECT REASON FROM BATCHHARBOR_AUDIT WHERE ACTION_KEY = ?", String.class,
				key);
		assertThat(stored).isEqualTo("retry with password=****** and Bearer ******");

		HttpResponse<String> auditResponse = this.viewer.get("/audit?execution=" + this.failed);
		assertThat(auditResponse.statusCode()).isEqualTo(200);
		assertThat(auditResponse.body()).doesNotContain("hunter2", "eyJhbGciOi.J9-x_y");
		assertThat(ConsoleClient.parse(auditResponse).get("items").get(0).get("reason").asString())
			.isEqualTo("retry with password=****** and Bearer ******");
	}

	@Test
	void riskyActionAsksForConfirmation() throws Exception {
		assertThat(allowedAction(this.operator, "ABANDON").get("warning").asString()).contains("never run again");
		HttpResponse<String> unconfirmed = act(this.operator, key(), "{\"type\": \"ABANDON\"}");
		PlainApplicationConsoleTests.assertProblem(unconfirmed, 409);
		assertThat(ConsoleClient.parse(unconfirmed).get("code").asString()).isEqualTo("confirmation-required");

		HttpResponse<String> confirmed = act(this.operator, key(),
				"{\"type\": \"ABANDON\", \"confirmation\": \"leaking\"}");

		assertThat(confirmed.statusCode()).isEqualTo(200);
		assertThat(this.viewer.json("/executions/" + this.failed).get("execution").get("state").asString())
			.isEqualTo("ABANDONED");
	}

	@Test
	void viewerOnlyLooks() throws Exception {
		HttpResponse<String> session = this.viewer.get("/session");
		assertThat(session.headers().firstValue("Set-Cookie")).as("the token would need an HTTP session").isEmpty();
		assertThat(ConsoleClient.parse(session).get("canAct").asBoolean()).isFalse();
		assertThat(ConsoleClient.parse(session).get("csrf").isNull()).isTrue();
		assertThat(allowedAction(this.viewer, "RESTART").get("reason").asString()).contains("BATCHHARBOR_OPERATOR");
		assertThat(this.anonymous.get("/executions").statusCode()).isEqualTo(401);
	}

	@Test
	void viewerReceivesTheStreamUntilItEnds() throws Exception {
		PlainApplicationConsoleTests.assertStreamTellsAboutANewExecution(this.viewer,
				() -> run(this.leaking,
						new JobParametersBuilder().addString("id", UUID.randomUUID().toString()).toJobParameters())
					.getId());
		assertThat(this.anonymous.get("/events").statusCode()).isEqualTo(401);
	}

	/** Being a user of the application is not enough. */
	@ParameterizedTest
	@ValueSource(strings = { "/events", "/dashboard", "/overview", "/jobs", "/executions", "/executions/1", "/actions/some-key", "/audit",
			"/unknown" })
	void customerOfTheApplicationSeesNothing(String path) throws Exception {
		ConsoleClient customer = this.anonymous.as("customer");

		HttpResponse<String> response = customer.get(path);

		PlainApplicationConsoleTests.assertProblem(response, 403);
		assertThat(ConsoleClient.parse(response).get("detail").asString()).contains("BATCHHARBOR_VIEWER");
		assertThat(customer.json("/session").get("user").asString()).isEqualTo("customer");
	}

	@Test
	void requestFromAnotherSiteIsRejected() throws Exception {
		this.operator.json("/session");
		assertThat(this.operator
			.send("POST", "/executions/" + this.failed + "/actions", "{\"type\": \"RESTART\"}", "Idempotency-Key", key())
			.statusCode()).as("403 from the filter, which may turn into 401 on the error page").isIn(401, 403);
		assertThat(this.viewer.json("/audit?execution=" + this.failed).get("items")).isEmpty();
	}

	@ParameterizedTest
	@ValueSource(strings = { "", "not json", "null", "[]", "{}", "{\"type\": \"DROP\"}" })
	void explainsABadBody(String body) throws Exception {
		HttpResponse<String> response = act(this.operator, key(), body);
		PlainApplicationConsoleTests.assertProblem(response, 400);
		assertThat(ConsoleClient.parse(response).get("detail").asString()).contains("RESTART");
	}

	@ParameterizedTest
	@ValueSource(strings = { "\\u0000", "\\ud800" })
	void rejectsAReasonThatCannotBeStored(String text) throws Exception {
		HttpResponse<String> response = act(this.operator, key(),
				"{\"type\": \"RESTART\", \"reason\": \"a" + text + "b\"}");
		PlainApplicationConsoleTests.assertProblem(response, 400);
		assertThat(ConsoleClient.parse(response).get("detail").asString()).contains("reason");
		assertThat(this.viewer.json("/audit?execution=" + this.failed).get("items")).isEmpty();
	}

	@Test
	void checksTheSizeAndTheKey() throws Exception {
		String tooLong = "{\"type\": \"RESTART\", \"reason\": \"" + "x".repeat(10_000) + "\"}";
		PlainApplicationConsoleTests.assertProblem(act(this.operator, key(), tooLong), 413);
		PlainApplicationConsoleTests.assertProblem(act(this.operator, "short", "{\"type\": \"RESTART\"}"), 400);
		PlainApplicationConsoleTests.assertProblem(this.operator.get("/actions/unknown-key"), 404);
	}

	@Configuration
	@EnableAutoConfiguration
	@Import(TestJobs.class)
	static class SecuredApplication {

		@Bean
		UserDetailsService users() {
			return new InMemoryUserDetailsManager(
					User.withUsername("viewer").password("{noop}viewer").roles("BATCHHARBOR_VIEWER").build(),
					User.withUsername("customer").password("{noop}customer").roles("USER").build(),
					User.withUsername("operator").password("{noop}operator").roles("BATCHHARBOR_OPERATOR").build());
		}

	}

}
