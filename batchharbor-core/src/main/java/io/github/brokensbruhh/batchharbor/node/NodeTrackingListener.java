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
		bind(jobExecution);
		this.jobStarts.started(jobExecution);
	}

	private void bind(JobExecution jobExecution) {
		try {
			this.repository.bind(jobExecution.getId(), this.heartbeat.nodeId());
		}
		catch (RuntimeException ex) {
			logger.warn("BatchHarbor could not record the node of job execution " + jobExecution.getId() + ": "
					+ ex.getMessage());
		}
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
		if (!recordEnd(jobExecution)) {
			// Only now, otherwise JobEndWatch could record the same end at the same time.
			this.jobStarts.ended(jobExecution.getId());
		}
	}

	/**
	 * Records jobs that are over although afterJob was not called or failed.
	 * @param patience how long Spring Batch may wait for the database to save the end
	 */
	void recordMissedEnds(Duration patience) {
		for (RunningJob job : this.jobStarts.missedEnds(patience)) {
			if (recordEnd(job.execution()) && !job.isEndSaved()) {
				logger.warn("Spring Batch could not save the end of job execution " + job.execution().getId()
						+ ". Recover it to be able to restart it");
			}
		}
	}

	private boolean recordEnd(JobExecution jobExecution) {
		try {
			markFinished(jobExecution, FailureCause.of(jobExecution, this.masker));
			this.jobStarts.endRecorded(jobExecution.getId());
			return true;
		}
		catch (RuntimeException ex) {
			logger.warn("BatchHarbor could not record the end of job execution " + jobExecution.getId()
					+ " and will try again: " + ex.getMessage());
			return false;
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
