package io.github.brokensbruhh.batchharbor.autoconfigure;

import java.util.ArrayList;
import java.util.List;

import io.github.brokensbruhh.batchharbor.node.NodeTrackingListener;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import org.springframework.batch.core.job.JobExecution;
import org.springframework.batch.core.job.JobInstance;
import org.springframework.batch.core.job.SimpleJob;
import org.springframework.batch.core.job.parameters.JobParameters;
import org.springframework.batch.core.listener.JobExecutionListener;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.core.Ordered;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.BDDMockito.willAnswer;
import static org.mockito.Mockito.mock;

class NodeTrackingPostProcessorTests {

	private final List<String> calls = new ArrayList<>();

	private final SimpleJob job = new SimpleJob("job");

	private NodeTrackingPostProcessor postProcessor;

	@BeforeEach
	void createPostProcessor() {
		this.job.setJobRepository(mock(JobRepository.class));
		NodeTrackingListener tracking = mock(NodeTrackingListener.class);
		willAnswer((call) -> this.calls.add("tracking before")).given(tracking).beforeJob(any());
		willAnswer((call) -> this.calls.add("tracking after")).given(tracking).afterJob(any());
		StaticListableBeanFactory beans = new StaticListableBeanFactory();
		beans.addBean("tracking", tracking);
		this.postProcessor = new NodeTrackingPostProcessor(beans.getBeanProvider(NodeTrackingListener.class));
	}

	private void run() throws Exception {
		this.postProcessor.postProcessAfterInitialization(this.job, "job");
		this.job.execute(new JobExecution(1L, new JobInstance(1L, "job"), new JobParameters()));
	}

	@Test
	void recordsTheEndAfterTheListenersOfTheApplication() throws Exception {
		this.job.registerJobExecutionListener(new ApplicationListener());
		this.job.registerJobExecutionListener(new OrderedApplicationListener());

		run();

		assertThat(this.calls).startsWith("tracking before").endsWith("tracking after").hasSize(6);
	}

	@Test
	void recordsTheNodeWhenAListenerOfTheApplicationFails() throws Exception {
		this.job.registerJobExecutionListener(new JobExecutionListener() {
			@Override
			public void beforeJob(JobExecution jobExecution) {
				throw new IllegalStateException("no license");
			}
		});

		run();

		assertThat(this.calls).containsExactly("tracking before", "tracking after");
	}

	private class ApplicationListener implements JobExecutionListener {

		@Override
		public void beforeJob(JobExecution jobExecution) {
			NodeTrackingPostProcessorTests.this.calls.add("application before");
		}

		@Override
		public void afterJob(JobExecution jobExecution) {
			NodeTrackingPostProcessorTests.this.calls.add("application after");
		}

	}

	private final class OrderedApplicationListener extends ApplicationListener implements Ordered {

		@Override
		public int getOrder() {
			return 0;
		}

	}

}
