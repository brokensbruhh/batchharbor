package io.github.brokensbruhh.batchharbor.action;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import io.github.brokensbruhh.batchharbor.node.JobStarts;
import io.github.brokensbruhh.batchharbor.node.NodeHeartbeat;
import io.github.brokensbruhh.batchharbor.node.NodeLiveness;
import io.github.brokensbruhh.batchharbor.node.NodeRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionDetails;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.BatchStatus;
import org.springframework.batch.core.ExitStatus;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.launch.JobOperator;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.ListableStepLocator;
import org.springframework.batch.core.step.StepExecution;
import org.springframework.batch.core.step.tasklet.TaskletStep;
import org.springframework.beans.factory.DisposableBean;
import org.springframework.core.NestedExceptionUtils;
import org.springframework.dao.ConcurrencyFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import org.springframework.jdbc.support.KeyHolder;

/**
 * Executes operator actions validated by {@link ActionPolicy} and records them in the audit log.
 * {@link JobOperator} does not verify node liveness or guard against concurrent restarts.
 */
public class ActionService implements DisposableBean {

	private static final Log logger = LogFactory.getLog(ActionService.class);

	private static final int MAX_ATTEMPTS = 10;

	/** Written here because Spring Batch 6.0 and 6.1 keep these keys in different classes. */
	private static final String STEP_TYPE_KEY = "batch.stepType";

	private static final String TASKLET_TYPE_KEY = "batch.taskletType";

	/** Chunk steps built with the old API are tasklets too, but they do save their position. */
	private static final String CHUNK_TASKLET = "org.springframework.batch.core.step.item.ChunkOrientedTasklet";

	/** Spring Batch marks a failed step as abandoned if the flow of the job goes on after it. */
	private static final Set<String> NEVER_REPEATED = Set.of(BatchStatus.COMPLETED.name(),
			BatchStatus.ABANDONED.name());

	private static final int MAX_TYPES_TO_READ = 100;

	private static final Duration START_TIMEOUT = Duration.ofSeconds(10);

	private static final Duration PATIENCE = Duration.ofSeconds(2);

	private static final long FIRST_PAUSE = 2_000;

	private static final long LONGEST_PAUSE = 60_000;

	private final JobRepository jobRepository;

	private final JobOperator jobOperator;

	private final JobLookup jobs;

	private final ExecutionQueryRepository queries;

	private final NodeRepository nodes;

	private final AuditRepository audit;

	private final JobStarts jobStarts;

	private final NodeHeartbeat heartbeat;

	private final int poolSize;

	private final ExecutorService executor;

	/** Writes the results that could not be written at once. */
	private final ScheduledExecutorService journal;

	private final ActionListener listener;

	private volatile boolean shuttingDown;

	/**
	 * @param poolSize how many restarted jobs may run here at the same time
	 */
	public ActionService(JobRepository jobRepository, JobOperator jobOperator, JobLookup jobs,
			ExecutionQueryRepository queries, NodeRepository nodes, AuditRepository audit, JobStarts jobStarts,
			NodeHeartbeat heartbeat, int poolSize) {
		this(jobRepository, jobOperator, jobs, queries, nodes, audit, jobStarts, heartbeat, poolSize,
				(type, outcome, duration) -> {
				});
	}

	/**
	 * @param poolSize how many restarted jobs may run here at the same time
	 * @param listener notified after each non-replayed action attempt
	 */
	public ActionService(JobRepository jobRepository, JobOperator jobOperator, JobLookup jobs,
			ExecutionQueryRepository queries, NodeRepository nodes, AuditRepository audit, JobStarts jobStarts,
			NodeHeartbeat heartbeat, int poolSize, ActionListener listener) {
		this.jobRepository = jobRepository;
		this.jobOperator = jobOperator;
		this.jobs = jobs;
		this.queries = queries;
		this.nodes = nodes;
		this.audit = audit;
		this.jobStarts = jobStarts;
		this.heartbeat = heartbeat;
		this.poolSize = poolSize;
		this.listener = listener;
		// Without a queue: a restart that waits for hours would surprise the operator.
		this.executor = new ThreadPoolExecutor(0, poolSize, 30, TimeUnit.SECONDS, new SynchronousQueue<>(),
				(task) -> new Thread(task, "batchharbor-restart"));
		this.journal = new ScheduledThreadPoolExecutor(1, (task) -> {
			Thread thread = new Thread(task, "batchharbor-journal");
			thread.setDaemon(true);
			return thread;
		}, new ThreadPoolExecutor.DiscardPolicy());
	}

	/**
	 * What can be done with the execution now.
	 */
	public List<ActionDecision> decisions(ExecutionDetails execution) {
		ActionPolicy.Facts facts = facts(execution);
		return Stream.of(ActionType.values()).map((type) -> ActionPolicy.decide(type, facts)).toList();
	}

	/**
	 * Does the action. A restart returns as soon as the new execution has started.
	 * @return the record of the action. It may be rejected, if this has been found out in the pool
	 * or by an earlier request with the same key
	 * @throws ActionRejectedException if the action is not possible now
	 */
	public ActionRecord execute(ActionRequest request) {
		long started = System.nanoTime();
		String outcome = null;
		try {
			Optional<ActionRecord> previous = findPrevious(request);
			if (previous.isPresent()) {
				return previous.get();
			}
			ActionDecision decision;
			try {
				decision = check(request, load(request.executionId()));
			}
			catch (ActionRejectedException ex) {
				// Another thread with the same key may have already finished this action.
				Optional<ActionRecord> concurrent = findPrevious(request);
				if (concurrent.isPresent()) {
					return concurrent.get();
				}
				throw ex;
			}
			previous = lock(request, decision.warning());
			if (previous.isPresent()) {
				return previous.get();
			}
			try {
				perform(request);
			}
			catch (ConfirmationRequiredException ex) {
				// The risk appeared after the first check. Nothing is done yet, the user may still agree.
				cancel(request.key());
				outcome = "confirmation_required";
				throw ex;
			}
			catch (ActionRejectedException ex) {
				finish(request.key(), ActionStatus.REJECTED, ex.getMessage(), null);
				outcome = "rejected";
				throw ex;
			}
			catch (Exception ex) {
				fail(request, ex);
			}
			catch (Error ex) {
				fail(request, ex);
				outcome = "failed";
				throw ex;
			}
			ActionRecord record = this.audit.find(request.key()).orElseThrow();
			outcome = record.status().name().toLowerCase(Locale.ROOT);
			return record;
		}
		catch (ConfirmationRequiredException ex) {
			if (outcome == null) {
				outcome = "confirmation_required";
			}
			throw ex;
		}
		catch (ActionRejectedException ex) {
			if (outcome == null) {
				outcome = "rejected";
			}
			throw ex;
		}
		catch (RuntimeException ex) {
			if (outcome == null) {
				outcome = "failed";
			}
			throw ex;
		}
		finally {
			if (outcome != null) {
				notifyListener(request.type(), outcome, Duration.ofNanos(System.nanoTime() - started));
			}
		}
	}

	private void notifyListener(ActionType type, String outcome, Duration duration) {
		try {
			this.listener.onAction(type, outcome, duration);
		}
		catch (RuntimeException ex) {
			logger.debug("Action listener failed", ex);
		}
	}

	private Optional<ActionRecord> findPrevious(ActionRequest request) {
		Optional<ActionRecord> previous = this.audit.find(request.key());
		previous.ifPresent((it) -> {
			if (it.executionId() != request.executionId() || it.type() != request.type()) {
				throw new ActionRejectedException("The idempotency key is already used for another action");
			}
		});
		return previous;
	}

	/**
	 * Locks the execution for this action.
	 * @return the record of the same request if it has been handled in the meantime
	 */
	private Optional<ActionRecord> lock(ActionRequest request, @Nullable String warning) {
		for (int attempt = 1;; attempt++) {
			KeyHolder id = new GeneratedKeyHolder();
			try {
				this.audit.begin(request, this.heartbeat.nodeId(), warning, id);
				return Optional.empty();
			}
			catch (DuplicateKeyException ex) {
				Optional<ActionRecord> previous = findPrevious(request);
				if (previous.isPresent()) {
					return previous;
				}
				this.audit.findActive(request.executionId()).ifPresent(this::releaseIfItsNodeIsDead);
			}
			catch (ConcurrencyFailureException ex) {
				logger.debug("Concurrent action lock conflict, retrying", ex);
			}
			catch (RuntimeException ex) {
				Number record = id.getKey();
				if (record != null) {
					// The lock may be saved, only the answer to the commit is lost.
					write("action " + request.key() + " has not started", () -> this.audit.cancel(record.longValue()));
				}
				throw ex;
			}
			if (attempt == MAX_ATTEMPTS) {
				throw tooManyConflicts();
			}
			pause(attempt);
		}
	}

	private void releaseIfItsNodeIsDead(ActionRecord active) {
		if (this.nodes.nodeLiveness(active.nodeId(), this.heartbeat.allowedSilence()) != NodeLiveness.DEAD) {
			throw new ActionRejectedException(
					"Another action is in progress: " + active.type() + " by " + active.user());
		}
		finish(active.key(), ActionStatus.FAILED, "The node died during the action", null);
	}

	private void perform(ActionRequest request) throws Exception {
		for (int attempt = 1;; attempt++) {
			// Check again, now under the lock: the execution may have changed since the first check.
			ExecutionDetails execution = load(request.executionId());
			check(request, execution);
			try {
				switch (request.type()) {
					case STOP -> this.jobOperator.stop(StopRequest.of(jobExecution(request), this.jobs));
					case ABANDON -> this.jobOperator.abandon(jobExecution(request));
					case RECOVER -> this.jobOperator.recover(jobExecution(request));
					case RESTART -> {
						restart(request, execution.summary().instanceId());
						return;
					}
				}
				finish(request.key(), ActionStatus.SUCCEEDED, null, null);
				return;
			}
			catch (ConcurrencyFailureException ex) {
				// The job saved its progress at the same moment. Spring Batch 6.1.1 does not do an action
				// in one transaction, so a part of it may be done, and the next attempt does the rest.
				if (request.type() == ActionType.STOP
						&& load(request.executionId()).status() == BatchStatus.STOPPED) {
					finish(request.key(), ActionStatus.SUCCEEDED, null, null);
					return;
				}
				if (attempt == MAX_ATTEMPTS) {
					throw tooManyConflicts();
				}
				pause(attempt);
			}
		}
	}

	/**
	 * The job runs in the pool, because {@link JobOperator#restart} usually returns only when
	 * the job ends. The result is recorded as soon as the job starts.
	 */
	private void restart(ActionRequest request, long instanceId) {
		if (this.shuttingDown) {
			throw new ActionRejectedException("This node is shutting down. Try again in a moment");
		}
		CompletableFuture<Long> started = this.jobStarts.expect(instanceId);
		CompletableFuture<Void> recorded = started.handle((newExecutionId, ex) -> {
			this.jobStarts.forget(instanceId, started);
			if (ex instanceof ActionRejectedException) {
				finish(request.key(), ActionStatus.REJECTED, ex.getMessage(), null);
			}
			else if (ex != null) {
				fail(request, ex);
			}
			else {
				finish(request.key(), ActionStatus.SUCCEEDED, null, newExecutionId);
			}
			return null;
		});
		try {
			this.executor.execute(() -> runRestartedJob(request, instanceId, started));
		}
		catch (RejectedExecutionException ex) {
			this.jobStarts.forget(instanceId, started);
			if (this.shuttingDown || this.executor.isShutdown()) {
				throw new ActionRejectedException("This node is shutting down. Try again in a moment");
			}
			throw new ActionRejectedException("This node already runs " + this.poolSize
					+ " restarted jobs, the limit is batchharbor.actions.pool-size");
		}
		try {
			recorded.get(START_TIMEOUT.toMillis(), TimeUnit.MILLISECONDS);
		}
		catch (TimeoutException ex) {
			logger.warn("Job execution " + request.executionId() + " is still being restarted");
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
		catch (ExecutionException ex) {
			logger.error("BatchHarbor could not record the restart of " + request.executionId(), ex);
		}
	}

	private void runRestartedJob(ActionRequest request, long instanceId, CompletableFuture<Long> started) {
		try {
			// Has no effect if the job listener has already reported the start.
			started.complete(launch(request, instanceId, started).getId());
		}
		catch (Exception | Error ex) {
			if (!started.completeExceptionally(ex)) {
				logger.error("The restarted job execution " + request.executionId() + " ended with an error", ex);
			}
			if (ex instanceof Error error) {
				throw error;
			}
		}
	}

	private JobExecution launch(ActionRequest request, long instanceId, CompletableFuture<Long> started)
			throws Exception {
		for (int attempt = 1;; attempt++) {
			boolean locked = this.audit.find(request.key())
				.filter((it) -> it.status() == ActionStatus.IN_PROGRESS)
				.isPresent();
			if (!locked) {
				throw new IllegalStateException("Another node considered this one dead and took over the execution");
			}
			try {
				return this.jobOperator.restart(jobExecution(request));
			}
			catch (IllegalArgumentException ex) {
				if (started.isDone() || !String.valueOf(ex.getMessage()).contains("Job must not be null")) {
					throw ex;
				}
				// The operator collects the jobs when it is created. A job that needs the operator is
				// created later, so it is missing there.
				throw new ActionRejectedException("The JobOperator of Spring Batch does not have this job. "
						+ "If the job uses JobOperator itself, inject it with @Lazy");
			}
			catch (ConcurrencyFailureException ex) {
				// PostgreSQL rejects one of two jobs that start at the same moment. It is safe to try
				// again only if nothing has started.
				if (started.isDone()
						|| !this.queries.findLatestAttempt(instanceId).equals(Optional.of(request.executionId()))) {
					throw ex;
				}
				if (attempt == MAX_ATTEMPTS) {
					throw tooManyConflicts();
				}
				pause(attempt);
			}
		}
	}

	/** Nothing has been done, so the user may safely try again. */
	private static ActionRejectedException tooManyConflicts() {
		return new ActionRejectedException("The execution keeps changing at the same moment. Try again");
	}

	private ActionDecision check(ActionRequest request, ExecutionDetails execution) {
		ActionDecision decision = ActionPolicy.decide(request.type(), facts(execution));
		if (!decision.allowed()) {
			throw new ActionRejectedException(String.valueOf(decision.reason()));
		}
		if (decision.warning() != null && !execution.summary().jobName().equals(request.confirmation())) {
			throw new ConfirmationRequiredException(decision.warning());
		}
		return decision;
	}

	private ExecutionDetails load(long executionId) {
		return this.queries.findExecution(executionId).orElseThrow(() -> new ExecutionNotFoundException(executionId));
	}

	private JobExecution jobExecution(ActionRequest request) {
		JobExecution execution = this.jobRepository.getJobExecution(request.executionId());
		if (execution == null) {
			throw new ExecutionNotFoundException(request.executionId());
		}
		return execution;
	}

	private ActionPolicy.Facts facts(ExecutionDetails execution) {
		long id = execution.summary().id();
		Job job = this.jobs.find(execution.summary().jobName());
		ActionPolicy.JobPresence presence = (job == null) ? ActionPolicy.JobPresence.UNKNOWN_JOB
				: job.isRestartable() ? ActionPolicy.JobPresence.RESTARTABLE : ActionPolicy.JobPresence.NOT_RESTARTABLE;
		boolean stepRunning = execution.steps()
			.stream()
			.anyMatch((step) -> BatchStatus.valueOf(step.status()).isRunning());
		// Recover marks a running step as failed, but its exit code stays as it was at the start.
		boolean recovered = execution.steps()
			.stream()
			.anyMatch((step) -> BatchStatus.FAILED.name().equals(step.status())
					&& ExitStatus.EXECUTING.getExitCode().equals(step.exitCode()));
		return new ActionPolicy.Facts(execution.status(), recovered,
				this.nodes.liveness(id, this.heartbeat.allowedSilence()), this.nodes.isFinished(id), stepRunning,
				execution.attempts().get(0).id() == id, presence, () -> interruptedTasklets(execution, job),
				() -> savedAfterDeath(execution.summary()));
	}

	/**
	 * The node itself may save a step after its last heartbeat, but not much later: the interval is
	 * at most half of {@code staleAfter}.
	 */
	private boolean savedAfterDeath(ExecutionSummary execution) {
		ExecutionSummary.Node node = execution.node();
		return node != null && this.queries.findLastStepUpdate(execution.id())
			.filter((it) -> it.isAfter(node.lastHeartbeatAt().plus(this.heartbeat.staleAfter().dividedBy(2))))
			.isPresent();
	}

	/**
	 * Steps that will run again and have no saved position. The type comes from what Spring Batch
	 * wrote down about the step, because a partition cannot be found in the job.
	 * @return null if the steps cannot be read
	 */
	private @Nullable List<String> interruptedTasklets(ExecutionDetails execution, @Nullable Job job) {
		try {
			Collection<String> jobSteps = (job instanceof ListableStepLocator steps) ? steps.getStepNames() : List.of();
			Map<StepGroup, List<ExecutionDetails.Step>> unfinished = execution.steps()
				.stream()
				.filter((step) -> step.startedAt() != null && !NEVER_REPEATED.contains(step.status()))
				.collect(Collectors.groupingBy((step) -> StepGroup.of(step.name(), jobSteps), LinkedHashMap::new,
						Collectors.toList()));
			List<String> tasklets = new ArrayList<>();
			unfinished.forEach((group, steps) -> {
				if (isTasklet(steps)) {
					tasklets.add(group.describe(steps.size()));
				}
			});
			return tasklets;
		}
		catch (RuntimeException ex) {
			// For example, a class from the saved context is not on this node. The execution must
			// still be visible, and the policy asks for confirmation.
			logger.warn("BatchHarbor could not read the steps of job execution " + execution.summary().id() + ": "
					+ NestedExceptionUtils.getMostSpecificCause(ex));
			return null;
		}
	}

	/**
	 * All steps of a group have the same type, so the first saved type is used. A crash leaves only
	 * a few without a type. If there are many, the contexts were deleted, and reading them all would
	 * take seconds.
	 */
	private boolean isTasklet(List<ExecutionDetails.Step> group) {
		for (ExecutionDetails.Step member : group.subList(0, Math.min(group.size(), MAX_TYPES_TO_READ))) {
			StepExecution step = this.jobRepository.getStepExecution(member.id());
			Object type = (step != null) ? step.getExecutionContext().get(STEP_TYPE_KEY) : null;
			if (type != null) {
				return TaskletStep.class.getName().equals(type)
						&& !CHUNK_TASKLET.equals(step.getExecutionContext().get(TASKLET_TYPE_KEY));
			}
		}
		return false;
	}

	private void fail(ActionRequest request, Throwable ex) {
		Throwable cause = (ex instanceof CompletionException && ex.getCause() != null) ? ex.getCause() : ex;
		logger.error(request.type() + " of job execution " + request.executionId() + " failed", cause);
		// The message may contain job parameters and therefore secrets, so only the log has it.
		finish(request.key(), ActionStatus.FAILED,
				NestedExceptionUtils.getMostSpecificCause(cause).getClass().getSimpleName() + ", see the application log",
				null);
	}

	private void finish(String key, ActionStatus status, @Nullable String message, @Nullable Long newExecutionId) {
		write("action " + key + " is " + status, () -> this.audit.finish(key, status, message, newExecutionId));
	}

	/** Does not throw: until this is recorded, nobody can do anything with the execution. */
	private void write(String fact, Runnable update) {
		try {
			persist(update);
		}
		catch (RuntimeException ex) {
			logger.warn("BatchHarbor could not record that " + fact + ", it will try again", ex);
			writeLater(fact, update, FIRST_PAUSE);
		}
	}

	/** Never gives up: nothing else releases the lock while this node is alive. */
	private void writeLater(String fact, Runnable update, long pause) {
		this.journal.schedule(() -> {
			try {
				update.run();
				logger.info("BatchHarbor recorded that " + fact);
			}
			catch (RuntimeException | Error ex) {
				long next = Math.min(pause * 2, LONGEST_PAUSE);
				if (next == LONGEST_PAUSE && pause < next) {
					logger.error("BatchHarbor still could not record that " + fact
							+ ". Its execution stays locked until then. The next attempts are once a minute", ex);
				}
				else {
					logger.debug("BatchHarbor could not record that " + fact, ex);
				}
				writeLater(fact, update, next);
			}
		}, pause, TimeUnit.MILLISECONDS);
	}

	private void cancel(String key) {
		try {
			persist(() -> this.audit.cancel(key));
		}
		catch (RuntimeException ex) {
			// The key cannot be used again, but the execution must not stay locked.
			finish(key, ActionStatus.REJECTED, "The action needs a confirmation. Try again", null);
		}
	}

	/** Retries audit writes so a transient DB error does not leave the execution locked. */
	private static void persist(Runnable update) {
		long start = System.nanoTime();
		for (int attempt = 1;; attempt++) {
			try {
				update.run();
				return;
			}
			catch (RuntimeException ex) {
				// Without the database every attempt lasts as long as the timeout of the pool, and the
				// user is waiting.
				if (attempt == MAX_ATTEMPTS || System.nanoTime() - start > PATIENCE.toNanos()) {
					throw ex;
				}
				pause(attempt);
			}
		}
	}

	private static void pause(int attempt) {
		try {
			Thread.sleep(20L * attempt);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException("Interrupted", ex);
		}
	}

	/** Reject new restarts once graceful shutdown has begun. */
	void refuseRestarts() {
		this.shuttingDown = true;
	}

	/** The same context may be started again after a stop. */
	void acceptRestarts() {
		this.shuttingDown = false;
	}

	@Override
	public void destroy() {
		this.executor.shutdown();
		this.journal.shutdownNow();
	}

	/**
	 * Partitions of one step, or a single step.
	 */
	private record StepGroup(String name, boolean partitions) {

		/** Partitions are named {@code step:partition}, but other steps may have a colon in the name too. */
		static StepGroup of(String stepName, Collection<String> jobSteps) {
			int colon = stepName.indexOf(':');
			return (colon < 0 || jobSteps.contains(stepName)) ? new StepGroup(stepName, false)
					: new StepGroup(stepName.substring(0, colon), true);
		}

		String describe(int unfinished) {
			return !this.partitions ? this.name
					: this.name + " (" + unfinished + ((unfinished == 1) ? " partition)" : " partitions)");
		}

	}

	/** Callback notified after a fresh action attempt finishes. */
	@FunctionalInterface
	public interface ActionListener {

		void onAction(ActionType type, String outcome, Duration duration);

	}

}
