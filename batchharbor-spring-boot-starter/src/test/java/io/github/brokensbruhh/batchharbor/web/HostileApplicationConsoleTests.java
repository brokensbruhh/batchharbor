package io.github.brokensbruhh.batchharbor.web;

import java.net.http.HttpResponse;
import java.util.Map;

import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.MethodParameter;
import org.springframework.http.MediaType;
import org.springframework.http.converter.HttpMessageConverter;
import org.springframework.http.server.ServerHttpRequest;
import org.springframework.http.server.ServerHttpResponse;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.servlet.mvc.method.annotation.ResponseBodyAdvice;

import static org.assertj.core.api.Assertions.assertThat;

/** An application whose global web settings would break an ordinary controller. */
@TestPropertySource(properties = { "server.servlet.context-path=/app", "batchharbor.path=/ops/batch",
		"batchharbor.masking.additional-keys=customer", "spring.jackson.property-naming-strategy=SNAKE_CASE",
		"spring.jackson.default-property-inclusion=non_null",
		"spring.datasource.hikari.auto-commit=false" })
class HostileApplicationConsoleTests extends AbstractConsoleTests {

	private final ConsoleClient console;

	private final ConsoleClient host;

	private final ConsoleClient ui;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private PlatformTransactionManager transactionManager;

	HostileApplicationConsoleTests(@LocalServerPort int port) {
		this.console = new ConsoleClient(port, "/app/ops/batch/api");
		this.host = new ConsoleClient(port, "/app");
		this.ui = new ConsoleClient(port, "/app/ops/batch");
	}

	@Test
	void settingsOfTheHostReallyChangeItsOwnResponses() throws Exception {
		assertThat(this.host.json("/anything").get("data").get("some_name").asString()).isEqualTo("host");
	}

	@Test
	void streamKeepsItsShape() throws Exception {
		PlainApplicationConsoleTests.assertStreamTellsAboutANewExecution(this.console,
				() -> run(this.leaking, new JobParametersBuilder().addLong("stream", System.nanoTime()).toJobParameters())
					.getId());
	}

	@Test
	void servesTheUserInterfaceUnderAnotherPath() throws Exception {
		PlainApplicationConsoleTests.assertServesTheUserInterface(this.ui, "batch/");
	}

	@Test
	void responseKeepsItsShape() throws Exception {
		long id = run(this.good, new JobParametersBuilder().addString("customerName", "Aliya").toJobParameters())
			.getId();
		JsonNode page = this.console.json("/executions?job=good");
		assertThat(page.get("items").get(0).get("node").get("hostName").asString()).as("our writes are committed")
			.isNotBlank();
		assertThat(page.propertyNames()).containsExactlyInAnyOrder("items", "nextCursor");
		assertThat(page.get("items").get(0).get("jobName").asString()).isEqualTo("good");
		JsonNode details = this.console.json("/executions/" + id);
		assertThat(details.get("failureCause").isNull()).isTrue();
		assertThat(details.get("parameters").get(0).get("value").asString()).isEqualTo("******");
	}

	@Test
	void errorsKeepTheirShapeAndDoNotLeakSql() throws Exception {
		PlainApplicationConsoleTests.assertProblem(this.console.get("/executions/999999"), 404);
		execute("ALTER TABLE BATCHHARBOR_EXECUTION_NODE RENAME TO HIDDEN_FOR_TEST");
		try {
			HttpResponse<String> response = this.console.get("/executions");
			PlainApplicationConsoleTests.assertProblem(response, 500);
			assertThat(response.body()).doesNotContainIgnoringCase("select").doesNotContainIgnoringCase("batch_");
		}
		finally {
			execute("ALTER TABLE HIDDEN_FOR_TEST RENAME TO BATCHHARBOR_EXECUTION_NODE");
		}
	}

	/** In a transaction, because auto-commit is off. */
	private void execute(String sql) {
		new TransactionTemplate(this.transactionManager).executeWithoutResult((status) -> this.jdbc.execute(sql));
	}

	@Configuration
	@EnableAutoConfiguration(excludeName = {
			"org.springframework.boot.security.autoconfigure.SecurityAutoConfiguration",
			"org.springframework.boot.security.autoconfigure.UserDetailsServiceAutoConfiguration",
			"org.springframework.boot.security.autoconfigure.web.servlet.ServletWebSecurityAutoConfiguration",
			"org.springframework.boot.security.autoconfigure.web.servlet.SecurityFilterAutoConfiguration" })
	@Import({ TestJobs.class, CatchAllController.class, Wrapper.class })
	static class HostileApplication {

	}

	@RestController
	static class CatchAllController {

		@GetMapping("/**")
		Name any() {
			return new Name("host");
		}

		record Name(String someName) {
		}

	}

	@RestControllerAdvice
	static class Wrapper implements ResponseBodyAdvice<Object> {

		@Override
		public boolean supports(MethodParameter returnType, Class<? extends HttpMessageConverter<?>> converterType) {
			return true;
		}

		@Override
		public Object beforeBodyWrite(@Nullable Object body, MethodParameter returnType, MediaType contentType,
				Class<? extends HttpMessageConverter<?>> converterType, ServerHttpRequest request,
				ServerHttpResponse response) {
			return Map.of("code", 0, "data", body);
		}

		@ExceptionHandler
		Map<String, String> handle(Exception ex) {
			return Map.of("message", "handled by the host");
		}

	}

}
