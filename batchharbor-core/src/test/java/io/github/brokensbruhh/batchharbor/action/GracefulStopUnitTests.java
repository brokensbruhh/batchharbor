package io.github.brokensbruhh.batchharbor.action;

import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import io.github.brokensbruhh.batchharbor.node.JobStarts;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.BDDMockito.given;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/** Moments that are hard to catch with real jobs, see also GracefulStopTests in the demo. */
class GracefulStopUnitTests {

	private final ActionService actions = mock(ActionService.class);

	private final JobStarts jobs = mock(JobStarts.class);

	@Test
	void asksAgainIfAnotherActionGotInTheWay() throws Exception {
		given(this.jobs.running()).willReturn(Map.of(1L, false));
		given(this.actions.execute(any())).willThrow(new ActionRejectedException("Another action is in progress"))
			.willAnswer((call) -> {
				given(this.jobs.running()).willReturn(Map.of());
				return null;
			});

		assertThat(stop(true, Duration.ofSeconds(10)).await(5, TimeUnit.SECONDS)).isTrue();

		verify(this.actions, times(2)).execute(argThat((it) -> it.executionId() == 1 && it.type() == ActionType.STOP));
	}

	@Test
	void stopsAJobThatStartsWhileAnotherOneIsStopping() throws Exception {
		given(this.jobs.running()).willReturn(Map.of(1L, false));
		given(this.actions.execute(any())).willAnswer((call) -> {
			long id = call.getArgument(0, ActionRequest.class).executionId();
			given(this.jobs.running()).willReturn((id == 1) ? Map.of(2L, false) : Map.of());
			return null;
		});

		assertThat(stop(true, Duration.ofSeconds(10)).await(5, TimeUnit.SECONDS)).isTrue();

		verify(this.actions).execute(argThat((it) -> it.executionId() == 2));
	}

	@Test
	void leavesOtherJobsAloneByDefault() throws Exception {
		given(this.jobs.running()).willReturn(Map.of(1L, false));

		assertThat(stop(false, Duration.ofSeconds(10)).await(5, TimeUnit.SECONDS)).isTrue();

		verify(this.actions).refuseRestarts();
		verify(this.actions, never()).execute(any());
	}

	@Test
	void hangingDatabaseDoesNotHoldTheShutdown() throws Exception {
		given(this.jobs.running()).willReturn(Map.of(1L, false));
		given(this.actions.execute(any())).willAnswer((call) -> {
			Thread.sleep(60_000);
			return null;
		});

		assertThat(stop(true, Duration.ofMillis(300)).await(5, TimeUnit.SECONDS)).isTrue();
	}

	private CountDownLatch stop(boolean allJobs, Duration timeout) {
		CountDownLatch stopped = new CountDownLatch(1);
		new GracefulStop(this.actions, this.jobs, allJobs, timeout).stop(stopped::countDown);
		return stopped;
	}

}
