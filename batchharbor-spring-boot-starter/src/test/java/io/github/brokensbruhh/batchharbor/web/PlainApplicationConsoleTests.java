package io.github.brokensbruhh.batchharbor.web;

import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.Callable;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;
import static org.awaitility.Awaitility.await;

/** An application that only added the dependency. */
class PlainApplicationConsoleTests extends AbstractConsoleTests {

	private final ConsoleClient console;

	private final int port;

	PlainApplicationConsoleTests(@LocalServerPort int port) {
		this.port = port;
		this.console = new ConsoleClient(port, "/batchharbor/api");
	}

	private static JobParameters numbered(long number) {
		return new JobParametersBuilder().addLong("number", number).toJobParameters();
	}

	@Test
	void listsExecutionsPageByPage() throws Exception {
		for (long i = 0; i < 3; i++) {
			run(this.good, numbered(i));
		}
		JsonNode first = this.console.json("/executions?job=good&state=completed&size=2");
		assertThat(first.get("items")).hasSize(2);
		JsonNode newest = first.get("items").get(0);
		assertThat(newest.propertyNames()).containsExactlyInAnyOrder("id", "instanceId", "jobName", "state",
				"startedAt", "endedAt", "durationMs", "node");
		assertThat(newest.get("jobName").asString()).isEqualTo("good");
		assertThat(newest.get("state").asString()).isEqualTo("COMPLETED");
		assertThat(newest.get("durationMs").isIntegralNumber()).isTrue();
		assertThat(newest.get("node").get("hostName").asString()).isNotBlank();
		assertThat(Instant.parse(newest.get("startedAt").asString())).isCloseTo(Instant.now(),
				within(1, ChronoUnit.MINUTES));

		JsonNode second = this.console
			.json("/executions?job=good&state=COMPLETED&size=2&cursor=" + first.get("nextCursor").asLong());
		assertThat(second.get("items")).hasSize(1);
		assertThat(second.get("nextCursor").isNull()).isTrue();
		assertThat(this.console.json("/executions?job=good&to=2020-01-01T00:00:00Z").get("items")).isEmpty();
		assertThat(this.console.json("/executions?job=good&from=2020-01-01T00:00:00%2B05:00").get("items")).hasSize(3);
		assertThat(this.console.json("/executions?state=STUCK,RUNNING&state=STOPPED").get("items")).isEmpty();
	}

	@Test
	void hidesSecretsEverywhereInDetails() throws Exception {
		long id = run(this.leaking,
				new JobParametersBuilder().addString("apiToken", "tok-12345")
					.addString("source", "sftp://bank:pa55@files/in")
					.addLong("number", 1L)
					.toJobParameters())
			.getId();
		HttpResponse<String> response = this.console.get("/executions/" + id);

		assertThat(response.body()).doesNotContain("tok-12345", "hunter2", "pa55");
		assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
		JsonNode details = ConsoleClient.parse(response);
		assertThat(details.get("execution").get("state").asString()).isEqualTo("FAILED");
		assertThat(details.get("failureCause").asString())
			.isEqualTo("IllegalStateException: Bank rejected ****** with password=******");
		assertThat(details.get("steps").get(0).get("exitMessage").asString()).contains("Bank rejected ******");
		assertThat(details.get("attempts").get(0).get("id").asLong()).isEqualTo(id);
		JsonNode token = details.get("parameters").get(0);
		assertThat(token.get("name").asString()).isEqualTo("apiToken");
		assertThat(token.get("value").asString()).isEqualTo("******");
		assertThat(token.get("masked").asBoolean()).isTrue();
		assertThat(details.get("parameters").get(1).get("value").asString()).isEqualTo("1");
		assertThat(details.get("parameters").get(1).get("masked").asBoolean()).isFalse();
	}

	@Test
	void hidesSecretsInSavedFailureCause(@Autowired NodeRepository nodes) throws Exception {
		long id = run(this.leaking,
				new JobParametersBuilder().addString("apiToken", "tok-db-secret")
					.addLong("number", 2L)
					.toJobParameters())
			.getId();

		assertThat(nodes.findFailureCause(id)).hasValue("IllegalStateException: Bank rejected ****** with password=******");
	}

	@Test
	void overviewAndJobs() throws Exception {
		run(this.good, numbered(100));
		JsonNode counts = this.console.json("/overview").get("counts");
		assertThat(counts.get("COMPLETED").asLong()).isPositive();
		assertThat(counts.get("STUCK").asLong()).isZero();
		// The snapshot may be a second old.
		await().untilAsserted(() -> assertThat(
				this.console.json("/jobs").valueStream().map((it) -> it.get("jobName").asString()))
			.contains("good"));
	}

	/** One such row used to break every page. */
	@Test
	void typoInTheStatusDoesNotBreakTheConsole(@Autowired JdbcTemplate jdbc) throws Exception {
		long id = run(this.leaking, numbered(300)).getId();
		jdbc.update("UPDATE BATCH_JOB_EXECUTION SET STATUS = 'DONE' WHERE JOB_EXECUTION_ID = ?", id);
		jdbc.update("UPDATE BATCH_STEP_EXECUTION SET STATUS = 'DONE' WHERE JOB_EXECUTION_ID = ?", id);

		assertThat(this.console.json("/executions").get("items").get(0).get("state").asString()).isEqualTo("UNKNOWN");
		assertThat(this.console.json("/overview").get("counts").get("UNKNOWN").asLong()).isEqualTo(1);
		JsonNode details = this.console.json("/executions/" + id);
		assertThat(details.get("execution").get("state").asString()).isEqualTo("UNKNOWN");
		assertThat(details.get("steps").get(0).get("status").asString()).isEqualTo("UNKNOWN");
	}

	@ParameterizedTest
	@ValueSource(strings = { "/executions?size=0", "/executions?size=201", "/executions?size=x",
			"/executions?state=BROKEN", "/executions?from=yesterday", "/executions?cursor=1.5", "/executions/abc",
			"/executions?job=%00", "/executions?to=%2B999999999-12-31T23:59:59Z" })
	void explainsBadParameters(String path) throws Exception {
		HttpResponse<String> response = this.console.get(path);
		assertProblem(response, 400);
		assertThat(ConsoleClient.parse(response).get("detail").asString()).startsWith("Parameter '");
	}

	@Test
	void streamTellsAboutANewExecution() throws Exception {
		assertStreamTellsAboutANewExecution(this.console, () -> run(this.leaking, numbered(System.nanoTime())).getId());
	}

	/** Otherwise closed tabs would use up the limit and keep the database busy. */
	@Test
	void closedConsoleIsForgotten(@Autowired LiveFeed live) throws Exception {
		await().atMost(Duration.ofSeconds(20)).until(() -> live.openStreams() == 0);
		try (ConsoleClient.Stream stream = this.console.stream("/events")) {
			stream.next();
			assertThat(live.openStreams()).isEqualTo(1);
		}
		await().atMost(Duration.ofSeconds(20)).until(() -> live.openStreams() == 0);
	}

	static void assertStreamTellsAboutANewExecution(ConsoleClient console, Callable<Long> job) throws Exception {
		try (ConsoleClient.Stream stream = console.stream("/events")) {
			assertThat(stream.response().headers().firstValue("Content-Type")).get()
				.asString()
				.startsWith("text/event-stream");
			assertThat(stream.response().headers().firstValue("X-Accel-Buffering")).hasValue("no");
			assertThat(stream.response().headers().firstValue("Cache-Control")).hasValue("no-cache, no-transform");
			assertThat(stream.next().get("dashboard").propertyNames()).containsExactlyInAnyOrder("counts", "jobs",
					"recent", "stuck");

			long id = job.call();

			JsonNode newest;
			do {
				newest = stream.next().get("dashboard").get("recent").get("items").get(0);
			}
			while (newest.get("id").asLong() != id || !newest.get("state").asString().equals("FAILED"));
			JsonNode snapshot = console.json("/dashboard");
			assertThat(snapshot.get("stale").asBoolean()).isFalse();
			assertThat(snapshot.get("dashboard").get("recent").get("items").get(0).get("id").asLong()).isEqualTo(id);
		}
	}

	@Test
	void servesTheUserInterface() throws Exception {
		assertServesTheUserInterface(new ConsoleClient(this.port, "/batchharbor"), "batchharbor/");
	}

	static void assertServesTheUserInterface(ConsoleClient client, String redirect) throws Exception {
		HttpResponse<String> withoutSlash = client.get("");
		assertThat(withoutSlash.statusCode()).isEqualTo(307);
		assertThat(withoutSlash.headers().firstValue("Location")).hasValue(redirect);

		HttpResponse<String> page = client.get("/");
		assertThat(page.statusCode()).isEqualTo(200);
		assertThat(page.headers().firstValue("Content-Type")).get().asString().startsWith("text/html");
		assertThat(page.headers().firstValue("Content-Security-Policy")).get().asString().contains("default-src 'none'");
		Matcher script = Pattern.compile("src=\"\\.(/assets/[^\"]+\\.js)\"").matcher(page.body());
		assertThat(script.find()).as(page.body()).isTrue();
		HttpResponse<String> asset = client.get(script.group(1));
		assertThat(asset.statusCode()).isEqualTo(200);
		assertThat(asset.headers().firstValue("Content-Type")).get().asString().contains("javascript");
		assertThat(asset.headers().firstValue("Cache-Control")).get().asString().contains("immutable");

		assertThat(client.get("/assets/missing.js").statusCode()).isEqualTo(404);
		assertThat(client.get("/assets/..%2Findex.html").statusCode()).isBetween(400, 404);
	}

	@Test
	void actionsAreOffByDefault() throws Exception {
		long id = run(this.leaking, numbered(200)).getId();
		JsonNode session = this.console.json("/session");
		assertThat(session.get("canAct").asBoolean()).isFalse();
		assertThat(session.get("denial").asString()).contains("batchharbor.actions.enabled");
		assertThat(this.console.json("/executions/" + id).get("allowedActions").valueStream())
			.hasSize(4)
			.noneMatch((it) -> it.get("allowed").asBoolean());
		assertProblem(this.console.send("POST", "/executions/" + id + "/actions"), 403);
		assertThat(this.console.json("/audit").get("items")).isEmpty();
	}

	@Test
	void unknownThingsAreNotFound() throws Exception {
		assertProblem(this.console.get("/executions/999999"), 404);
		assertProblem(this.console.get("/nothing"), 404);
		assertProblem(this.console.send("DELETE", "/executions/1"), 404);
	}

	static void assertProblem(HttpResponse<String> response, int status) {
		assertThat(response.statusCode()).isEqualTo(status);
		assertThat(response.headers().firstValue("Content-Type")).hasValue("application/problem+json");
		assertThat(ConsoleClient.parse(response).get("status").asInt()).isEqualTo(status);
	}

	@Configuration
	@EnableAutoConfiguration(excludeName = {
			"org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
			"org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration",
			"org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
			"org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration" })
	@Import(TestJobs.class)
	static class PlainApplication {

	}

}
