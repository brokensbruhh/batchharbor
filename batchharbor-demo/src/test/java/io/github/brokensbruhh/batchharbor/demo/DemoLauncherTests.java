package io.github.brokensbruhh.batchharbor.demo;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
class DemoLauncherTests {

	private static EmbeddedPostgres postgres;

	@Autowired
	private DemoLauncher launcher;

	@Autowired
	private Job cleanup;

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

	@Test
	void jobsStartedAtTheSameMomentAllRun() throws Exception {
		List<Callable<JobExecution>> launches = new ArrayList<>();
		for (long run = 0; run < 40; run++) {
			long id = run;
			launches.add(() -> this.launcher.start(this.cleanup,
					new JobParametersBuilder().addLong("run", id).toJobParameters()));
		}
		ExecutorService twoNodes = Executors.newFixedThreadPool(2);
		try {
			for (Future<JobExecution> launch : twoNodes.invokeAll(launches)) {
				assertThat(launch.get().getStatus()).isEqualTo(BatchStatus.COMPLETED);
			}
		}
		finally {
			twoNodes.shutdownNow();
		}
	}

}
