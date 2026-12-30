package io.github.brokensbruhh.batchharbor.web;

import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import io.github.brokensbruhh.batchharbor.query.Dashboard;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import io.github.brokensbruhh.batchharbor.query.Page;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

class LiveStreamShutdownTests {

	private EmbeddedPostgres postgres;

	@BeforeEach
	void startPostgres() throws IOException {
		this.postgres = EmbeddedPostgres.start();
	}

	@AfterEach
	void stopPostgres() throws IOException {
		this.postgres.close();
	}

	private ConfigurableApplicationContext run(Class<?>... application) {
		return new SpringApplicationBuilder(application).run("--server.port=0", "--spring.batch.job.enabled=false",
				"--spring.batch.jdbc.initialize-schema=always", "--batchharbor.schema.initialize=true",
				"--spring.datasource.username=postgres", "--spring.datasource.password=postgres",
				"--spring.datasource.url=" + this.postgres.getJdbcUrl("postgres", "postgres"));
	}

	private static int port(ConfigurableApplicationContext application) {
		return application.getEnvironment().getRequiredProperty("local.server.port", Integer.class);
	}

	/** Spring Boot waits for open requests when it stops, by default for 30 seconds. */
	@Test
	void openConsoleDoesNotDelayTheShutdown() throws Exception {
		try (ConfigurableApplicationContext application = run(PlainApplicationConsoleTests.PlainApplication.class);
				ConsoleClient.Stream stream = new ConsoleClient(port(application), "/batchharbor/api").stream("/events")) {
			assertThat(stream.next().get("dashboard").isObject()).isTrue();
			long start = System.nanoTime();

			application.close();

			assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
			assertThat(stream.awaitEnd(5, TimeUnit.SECONDS)).isTrue();
		}
	}

	/** For example, on a laptop that went to sleep. */
	@Test
	void neitherDoesAConsoleThatDoesNotRead() throws Exception {
		try (ConfigurableApplicationContext application = run(PlainApplicationConsoleTests.PlainApplication.class,
				LargeHistory.class); Socket socket = new Socket()) {
			socket.setReceiveBufferSize(4096);
			socket.connect(new InetSocketAddress(InetAddress.getLoopbackAddress(), port(application)));
			socket.getOutputStream()
				.write("GET /batchharbor/api/events HTTP/1.1\r\nHost: localhost\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
			await().until(() -> LargeHistory.reads.get() > 30);
			long start = System.nanoTime();

			application.close();

			assertThat(Duration.ofNanos(System.nanoTime() - start)).isLessThan(Duration.ofSeconds(10));
		}
	}

	/** Every snapshot is new and takes a megabyte, more than the buffers of a connection hold after a few of them. */
	@Configuration(proxyBeanMethods = false)
	static class LargeHistory {

		private static final AtomicInteger reads = new AtomicInteger();

		@Bean
		@Primary
		LiveFeed largeLiveFeed() {
			Duration interval = Duration.ofMillis(50);
			return new LiveFeed(LargeHistory::read, Clock.systemUTC(),
					new LiveFeed.Timing(interval, Duration.ofMinutes(1), Duration.ofMinutes(1), Duration.ofMinutes(1)));
		}

		private static Dashboard read() {
			ExecutionSummary execution = new ExecutionSummary(reads.incrementAndGet(), 1, "x".repeat(1_000_000),
					ExecutionState.COMPLETED, Instant.EPOCH, Instant.EPOCH, Duration.ZERO, null);
			return new Dashboard(Map.of(), List.of(), new Page<>(List.of(execution), null), List.of());
		}

	}

}
