package io.github.brokensbruhh.batchharbor.node;

import java.util.List;

import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.listener.JobExecutionListener;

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
		this.jobStarts.started(jobExecution.getJobInstance().getId(), jobExecution.getId());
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

	@Override
	public void afterJob(JobExecution jobExecution) {
		try {
			this.repository.markFinished(jobExecution.getId(), FailureCause.of(jobExecution, this.masker));
		}
		catch (RuntimeException ex) {
			logger.warn("BatchHarbor could not record the end of job execution " + jobExecution.getId() + ": "
					+ ex.getMessage());
		}
		finally {
			this.jobStarts.ended(jobExecution.getId());
		}
	}

}
