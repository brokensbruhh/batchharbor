package io.github.brokensbruhh.batchharbor.demo;

import java.util.ArrayList;
import java.util.List;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

import org.springframework.boot.SpringApplication;

/**
 * The whole demo without Docker: PostgreSQL, the main node and a node that crashes. Data is
 * gone after exit. Run with {@code mvnw spring-boot:test-run -pl batchharbor-demo -am} and open
 * http://localhost:8080. Users: viewer / viewer, operator / operator.
 */
public final class LocalDemo {

	private static final int DATABASE_PORT = 15432;

	private LocalDemo() {
	}

	public static void main(String[] args) throws Exception {
		EmbeddedPostgres postgres = EmbeddedPostgres.builder().setPort(DATABASE_PORT).start();
		List<String> database = List.of("--spring.datasource.url=" + postgres.getJdbcUrl("postgres", "postgres"),
				"--spring.datasource.username=postgres", "--spring.datasource.password=postgres");
		List<String> crashingNode = new ArrayList<>(database);
		crashingNode.addAll(List.of("--demo.scenario=crash", "--demo.crash-at-order=25"));
		WorkerJvm.start("local-demo-crash", crashingNode);

		SpringApplication application = new SpringApplication(DemoApplication.class);
		List<String> mainNode = new ArrayList<>(database);
		mainNode.add("--demo.scenario=main");
		application.run(mainNode.toArray(String[]::new));
	}

}
