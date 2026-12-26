package io.github.brokensbruhh.batchharbor.autoconfigure;

import io.github.brokensbruhh.batchharbor.node.NodeTrackingListener;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.batch.core.job.AbstractJob;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.listener.JobExecutionListener;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.Ordered;

/**
 * Adds {@link NodeTrackingListener} to every job bean. The listener is looked up when a job
 * starts, so this post-processor does not force early creation of the data source.
 */
class NodeTrackingPostProcessor implements BeanPostProcessor {

	private static final Log logger = LogFactory.getLog(NodeTrackingPostProcessor.class);

	private final ObjectProvider<NodeTrackingListener> listener;

	NodeTrackingPostProcessor(ObjectProvider<NodeTrackingListener> listener) {
		this.listener = listener;
	}

	@Override
	public Object postProcessAfterInitialization(Object bean, String beanName) {
		if (bean instanceof AbstractJob job) {
			job.registerJobExecutionListener(new OrderedListener(this.listener));
			job.registerJobExecutionListener(new EndSavedListener(this.listener));
		}
		else if (bean instanceof Job) {
			logger.warn("BatchHarbor cannot track the node of job '" + beanName + "': " + bean.getClass().getName()
					+ " does not extend AbstractJob");
		}
		return bean;
	}

	/** Has no order and is added last, so it is the first one called in afterJob. */
	private record EndSavedListener(ObjectProvider<NodeTrackingListener> listener) implements JobExecutionListener {

		@Override
		public void afterJob(JobExecution jobExecution) {
			this.listener.ifAvailable((it) -> it.endSaved(jobExecution));
		}

	}

	/**
	 * Highest precedence: called first in beforeJob and last in afterJob, because Spring Batch
	 * calls afterJob in reverse order.
	 */
	private record OrderedListener(ObjectProvider<NodeTrackingListener> listener)
			implements JobExecutionListener, Ordered {

		@Override
		public void beforeJob(JobExecution jobExecution) {
			this.listener.ifAvailable((it) -> it.beforeJob(jobExecution));
		}

		@Override
		public void afterJob(JobExecution jobExecution) {
			this.listener.ifAvailable((it) -> it.afterJob(jobExecution));
		}

		@Override
		public int getOrder() {
			return HIGHEST_PRECEDENCE;
		}

	}

}
