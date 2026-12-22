package io.github.brokensbruhh.batchharbor.demo;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Starts settleOrders on a node that dies halfway and leaves the execution in STARTED.
 */
@Component
@ConditionalOnProperty(name = "demo.scenario", havingValue = "crash")
class CrashingNodeScenario implements ApplicationRunner {

	private final DemoLauncher launcher;

	private final JobRepository jobRepository;

	private final Job settleOrders;

	CrashingNodeScenario(DemoLauncher launcher, JobRepository jobRepository, Job settleOrders) {
		this.launcher = launcher;
		this.jobRepository = jobRepository;
		this.settleOrders = settleOrders;
	}

	@Override
	public void run(ApplicationArguments args) throws Exception {
		if (this.jobRepository.getLastJobInstance("settleOrders") == null) {
			this.launcher.start(this.settleOrders,
					new JobParametersBuilder().addString("batch", "orders")
						.addLong("total", 60L)
						.addLong("delayMs", 100L)
						.toJobParameters());
		}
	}

}
