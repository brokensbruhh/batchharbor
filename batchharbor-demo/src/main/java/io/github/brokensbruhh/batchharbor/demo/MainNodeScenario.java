package io.github.brokensbruhh.batchharbor.demo;

import java.time.LocalDate;
import java.util.Set;
import java.util.UUID;

import io.github.brokensbruhh.batchharbor.action.ActionRequest;
import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.ActionType;

import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobExecutionException;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.job.parameters.JobParametersBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.ApplicationListener;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Fills an empty database with completed, failed, abandoned and stopped executions, then
 * keeps one job running so that there is always something live to look at.
 */
@Component
@ConditionalOnProperty(name = "demo.scenario", havingValue = "main")
class MainNodeScenario implements ApplicationRunner, ApplicationListener<ContextClosedEvent> {

	private static final long PAYMENTS = 40_000;

	private static final long BROKEN_PAYMENT = 31_200;

	private static final long REPORTS = 120;

	private final DemoLauncher launcher;

	private final ActionService actions;

	private final JobRepository jobRepository;

	private final JdbcTemplate jdbc;

	private final Job cleanup;

	private final Job importPayments;

	private final Job syncCatalog;

	private final Job buildReports;

	private final long reportDelayMs;

	private volatile boolean closing;

	MainNodeScenario(DemoLauncher launcher, ActionService actions, JobRepository jobRepository, JdbcTemplate jdbc,
			Job cleanup, Job importPayments, Job syncCatalog, Job buildReports,
			@Value("${demo.report-delay-ms}") long reportDelayMs) {
		this.launcher = launcher;
		this.actions = actions;
		this.jobRepository = jobRepository;
		this.jdbc = jdbc;
		this.cleanup = cleanup;
		this.importPayments = importPayments;
		this.syncCatalog = syncCatalog;
		this.buildReports = buildReports;
		this.reportDelayMs = reportDelayMs;
	}

	@Override
	public void run(ApplicationArguments args) throws Exception {
		if (this.jobRepository.getLastJobInstance("cleanup") == null) {
			fillHistory();
		}
		new Thread(this::keepReportsRunning, "demo-reports").start();
	}

	private void fillHistory() throws Exception {
		LocalDate today = LocalDate.now();
		for (int daysAgo = 3; daysAgo > 0; daysAgo--) {
			this.launcher.start(this.cleanup, forDate(today.minusDays(daysAgo)));
		}
		act(importBrokenFile(today.minusDays(1)), ActionType.ABANDON, "The bank sent a new file");
		importBrokenFile(today);
		this.launcher.start(this.syncCatalog, forDate(today));
		stopReports();
	}

	private static JobParameters forDate(LocalDate date) {
		return new JobParametersBuilder().addLocalDate("date", date).toJobParameters();
	}

	private JobExecution importBrokenFile(LocalDate date) throws Exception {
		String batch = "payments-" + date;
		this.jdbc.update("INSERT INTO DEMO_BROKEN_PAYMENT (BATCH_NAME, PAYMENT_NO) VALUES (?, ?)", batch,
				BROKEN_PAYMENT);
		return this.launcher.start(this.importPayments,
				new JobParametersBuilder().addString("batch", batch)
					.addLong("total", PAYMENTS)
					.addLong("delayMs", 0L)
					.toJobParameters());
	}

	private void stopReports() throws Exception {
		Thread reports = new Thread(this::startReports, "demo-stopped-reports");
		reports.start();
		Set<JobExecution> running = this.jobRepository.findRunningJobExecutions("buildReports");
		while (reports.isAlive() && running.stream().allMatch((it) -> it.getStepExecutions().isEmpty())) {
			Thread.sleep(200);
			running = this.jobRepository.findRunningJobExecutions("buildReports");
		}
		if (!running.isEmpty()) {
			act(running.iterator().next(), ActionType.STOP, "To show what a stopped job looks like");
		}
		reports.join();
	}

	private void act(JobExecution execution, ActionType type, String reason) {
		this.actions.execute(new ActionRequest(UUID.randomUUID().toString(), execution.getId(), type, "demo", reason,
				execution.getJobInstance().getJobName()));
	}

	private void keepReportsRunning() {
		while (!this.closing && startReports()) {
			// The next run starts as soon as the previous one ends.
		}
	}

	/** Comes before the running job is stopped, so the next one does not start. */
	@Override
	public void onApplicationEvent(ContextClosedEvent event) {
		this.closing = true;
	}

	private boolean startReports() {
		try {
			this.launcher.start(this.buildReports,
					new JobParametersBuilder().addLong("startedAt", System.currentTimeMillis())
						.addLong("total", REPORTS)
						.addLong("delayMs", this.reportDelayMs)
						.toJobParameters());
			return true;
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return false;
		}
		catch (JobExecutionException | RuntimeException ex) {
			return false;
		}
	}

}
