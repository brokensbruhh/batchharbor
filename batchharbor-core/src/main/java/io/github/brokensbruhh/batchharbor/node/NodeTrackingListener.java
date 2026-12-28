package io.github.brokensbruhh.batchharbor.node;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.listener.JobExecutionListener;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.PermissionDeniedDataAccessException;
import org.springframework.jdbc.BadSqlGrammarException;

/**
 * Records which node runs a job execution and when that node finished it. A failure here is
 * logged and never fails the job.
 */
public class NodeTrackingListener implements JobExecutionListener {

	private static final Log logger = LogFactory.getLog(NodeTrackingListener.class);

	private final NodeRepository repository;

	private final NodeHeartbeat heartbeat;

	private final JobStarts jobStarts;

	private final SecretMasker masker;

	public NodeTrackingListener(NodeRepository repository, NodeHeartbeat heartbeat, JobStarts jobStarts) {
		this(repository, heartbeat, jobStarts, new SecretMasker(List.of()));
	}

	public NodeTrackingListener(NodeRepository repository, NodeHeartbeat heartbeat, JobStarts jobStarts,
			SecretMasker masker) {
		this.repository = repository;
		this.heartbeat = heartbeat;
		this.jobStarts = jobStarts;
		this.masker = masker;
	}

	@Override
	public void beforeJob(JobExecution jobExecution) {
		boolean nodeRecorded = false;
		try {
			this.repository.bind(jobExecution.getId(), this.heartbeat.nodeId());
			nodeRecorded = true;
		}
		catch (RuntimeException ex) {
			logger.warn("BatchHarbor could not record the node of job execution " + jobExecution.getId()
					+ " and will try again: " + NodeHeartbeat.reasonOf(ex));
		}
		this.jobStarts.started(jobExecution, nodeRecorded);
	}

	/**
	 * Must be called before the other listeners of afterJob: by then Spring Batch has saved the end
	 * of the job.
	 */
	public void endSaved(JobExecution jobExecution) {
		this.jobStarts.endSaved(jobExecution.getId());
	}

	@Override
	public void afterJob(JobExecution jobExecution) {
		RunningJob job = this.jobStarts.find(jobExecution);
		try {
			if (recordEnd(job)) {
				return;
			}
		}
		catch (RuntimeException ex) {
			logger.warn("BatchHarbor could not record the end of job execution " + job.id() + " and will try again: "
					+ NodeHeartbeat.reasonOf(ex));
		}
		// Only now, otherwise JobEndWatch could record the same end at the same time.
		this.jobStarts.ended(job);
	}

	/**
	 * Records what beforeJob and afterJob could not, or were not called for.
	 * @param patience how long Spring Batch may wait for the database to save the end
	 */
	void recordMissed(Duration patience) {
		for (RunningJob job : this.jobStarts.all()) {
			try {
				if (job.isOver(patience)) {
					if (recordEnd(job) && !job.isEndSaved()) {
						logger.warn("Spring Batch could not save the end of job execution " + job.id()
								+ ". Recover it to be able to restart it");
					}
				}
				else if (!job.isNodeRecorded()) {
					write(job, false);
				}
			}
			catch (RuntimeException ex) {
				logger.debug("BatchHarbor still could not record job execution " + job.id(), ex);
			}
		}
	}

	/** Returns false if another thread is recording the job at the moment. */
	private boolean recordEnd(RunningJob job) {
		try {
			if (!write(job, true)) {
				return false;
			}
		}
		catch (BadSqlGrammarException | PermissionDeniedDataAccessException ex) {
			// Another attempt would not help, and such jobs would pile up in memory.
			logger.warn("BatchHarbor could not record job execution " + job.id()
					+ ", check that the BATCHHARBOR_* tables exist: " + NodeHeartbeat.reasonOf(ex));
		}
		this.jobStarts.remove(job);
		return true;
	}

	/** Does not wait for the other thread: JobEndWatch may be waiting for a connection itself. */
	private boolean write(RunningJob job, boolean withEnd) {
		if (!job.writing().tryLock()) {
			return false;
		}
		try {
			if (!job.isNodeRecorded()) {
				this.repository.bind(job.id(), this.heartbeat.nodeId());
				job.nodeRecorded();
			}
			if (withEnd) {
				markFinished(job.execution(), FailureCause.of(job.execution(), this.masker));
			}
			return true;
		}
		finally {
			job.writing().unlock();
		}
	}

	/** The cause may contain characters that the database encoding cannot store. */
	private void markFinished(JobExecution jobExecution, @Nullable String failureCause) {
		long id = jobExecution.getId();
		LocalDateTime end = jobExecution.getEndTime();
		Duration ago = (end != null) ? Duration.between(end, LocalDateTime.now()) : Duration.ZERO;
		try {
			this.repository.markFinished(id, failureCause, ago);
		}
		catch (DataAccessException ex) {
			if (failureCause == null) {
				throw ex;
			}
			logger.warn("BatchHarbor could not record the failure cause of job execution " + id + ": "
					+ ex.getMessage());
			this.repository.markFinished(id, null, ago);
		}
	}

}
