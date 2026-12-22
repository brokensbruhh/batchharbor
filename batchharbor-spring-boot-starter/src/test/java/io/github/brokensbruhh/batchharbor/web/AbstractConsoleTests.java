package io.github.brokensbruhh.batchharbor.web;

import java.io.IOException;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = { "spring.batch.job.enabled=false", "spring.batch.jdbc.initialize-schema=always",
				"batchharbor.schema.initialize=true" })
abstract class AbstractConsoleTests {

	private static EmbeddedPostgres postgres;

	@Autowired
	JobOperator jobOperator;

	@Autowired
	Job good;

	@Autowired
	Job leaking;

	@DynamicPropertySource
	static void dataSource(DynamicPropertyRegistry registry) throws IOException {
		postgres = EmbeddedPostgres.start();
		registry.add("spring.datasource.url", () -> postgres.getJdbcUrl("postgres", "postgres"));
		registry.add("spring.datasource.username", () -> "postgres");
		registry.add("spring.datasource.password", () -> "postgres");
	}

	@AfterAll
	static void stopPostgres() throws IOException {
		postgres.close();
	}

	JobExecution run(Job job, JobParameters parameters) throws Exception {
		return this.jobOperator.start(job, parameters);
	}

}
