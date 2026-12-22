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
			job.registerJobExecutionListener(new JobExecutionListener() {
				@Override
				public void beforeJob(JobExecution jobExecution) {
					NodeTrackingPostProcessor.this.listener.ifAvailable((it) -> it.beforeJob(jobExecution));
				}

				@Override
				public void afterJob(JobExecution jobExecution) {
					NodeTrackingPostProcessor.this.listener.ifAvailable((it) -> it.afterJob(jobExecution));
				}
			});
		}
		else if (bean instanceof Job) {
			logger.warn("BatchHarbor cannot track the node of job '" + beanName + "': " + bean.getClass().getName()
					+ " does not extend AbstractJob");
		}
		return bean;
	}

}
