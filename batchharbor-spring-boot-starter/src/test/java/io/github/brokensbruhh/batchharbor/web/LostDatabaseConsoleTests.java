package io.github.brokensbruhh.batchharbor.web;

import java.net.http.HttpResponse;
import java.util.List;

import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;

import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.TestPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

/** The database goes away while the console is open. */
@TestPropertySource(properties = "spring.datasource.hikari.connection-timeout=250")
@ExtendWith(OutputCaptureExtension.class)
class LostDatabaseConsoleTests extends AbstractConsoleTests {

	private final ConsoleClient console;

	LostDatabaseConsoleTests(@LocalServerPort int port) {
		this.console = new ConsoleClient(port, "/batchharbor/api");
	}

	/** An open page repeats its requests, and with stack traces nothing else could be found in the log. */
	@Test
	void writesOneLineAboutEveryRequest(@Autowired HikariDataSource pool, CapturedOutput output) throws Exception {
		long id = run(this.good, new JobParameters()).getId();
		postgres.close();
		pool.getHikariPoolMXBean().softEvictConnections();

		List<String> paths = List.of("/executions/" + id, "/executions?state=FAILED", "/overview", "/audit");
		for (String path : paths) {
			assertDatabaseIsLost(path);
		}
		// LiveFeed answers these and writes about the database once.
		assertDatabaseIsLost("/jobs");
		assertDatabaseIsLost("/dashboard");

		assertThat(output.toString().lines().filter((it) -> it.contains("ConsoleApi"))).hasSameSizeAs(paths)
			.allMatch((it) -> it.contains("Connection is not available"));
	}

	private void assertDatabaseIsLost(String path) throws Exception {
		HttpResponse<String> response = this.console.get(path);
		PlainApplicationConsoleTests.assertProblem(response, 503);
		assertThat(ConsoleClient.parse(response).get("detail").asString())
			.isEqualTo("BatchHarbor cannot read the database, see the application log");
	}

	@Configuration
	@Import(PlainApplicationConsoleTests.PlainApplication.class)
	static class Application {

	}

}
