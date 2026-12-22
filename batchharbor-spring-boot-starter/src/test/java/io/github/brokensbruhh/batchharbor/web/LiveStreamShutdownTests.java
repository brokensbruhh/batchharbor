package io.github.brokensbruhh.batchharbor.web;

import java.time.Duration;
import java.util.concurrent.TimeUnit;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.Test;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;

import static org.assertj.core.api.Assertions.assertThat;

class LiveStreamShutdownTests {

	/** Spring Boot waits for open requests when it stops, by default for 30 seconds. */
	@Test
	void openConsoleDoesNotDelayTheShutdown() throws Exception {
		try (EmbeddedPostgres postgres = EmbeddedPostgres.start()) {
			ConfigurableApplicationContext application = new SpringApplicationBuilder(
					PlainApplicationConsoleTests.PlainApplication.class)
				.run("--server.port=0", "--spring.batch.job.enabled=false", "--spring.batch.jdbc.initialize-schema=always",
						"--batchharbor.schema.initialize=true", "--spring.datasource.username=postgres",
						"--spring.datasource.password=postgres",
						"--spring.datasource.url=" + postgres.getJdbcUrl("postgres", "postgres"));
			int port = application.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
			try (ConsoleClient.Stream stream = new ConsoleClient(port, "/batchharbor/api").stream("/events")) {
				assertThat(stream.next().get("dashboard").isObject()).isTrue();
				long start = System.nanoTime();

				application.close();

				assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
				assertThat(stream.awaitEnd(5, TimeUnit.SECONDS)).isTrue();
			}
			finally {
				application.close();
			}
		}
	}

}
