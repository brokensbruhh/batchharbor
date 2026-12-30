package io.github.brokensbruhh.batchharbor.web;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.IntStream;

import io.github.brokensbruhh.batchharbor.query.Dashboard;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import io.github.brokensbruhh.batchharbor.query.Page;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.http.HttpStatus;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.servlet.function.ServerResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.BDDMockito.given;
import static org.mockito.BDDMockito.then;
import static org.mockito.BDDMockito.willThrow;
import static org.mockito.Mockito.mock;

class LiveFeedTests {

	private static final Duration LONG = Duration.ofMinutes(10);

	private final AtomicInteger reads = new AtomicInteger();

	private volatile Dashboard dashboard = running(1, Duration.ZERO);

	private volatile boolean databaseIsDown;

	private LiveFeed feed = feed(LONG, LONG);

	private LiveFeed feed(Duration idle, Duration maxAge) {
		return feed(idle, maxAge, 200);
	}

	private LiveFeed feed(Duration idle, Duration maxAge, int maxClients) {
		return feed(new LiveFeed.Timing(Duration.ofMillis(50), idle, maxAge, LONG), maxClients);
	}

	private LiveFeed feed(LiveFeed.Timing timing, int maxClients) {
		return new LiveFeed(() -> {
			this.reads.incrementAndGet();
			if (this.databaseIsDown) {
				throw new IllegalStateException("connection refused");
			}
			return this.dashboard;
		}, Clock.systemUTC(), timing, maxClients);
	}

	/** The feed rests nine times longer than a read takes, so the first one must not load the classes. */
	@BeforeAll
	static void loadClasses() {
		JsonResponses.MAPPER.writeValueAsString(ApiModel.Dashboard.of(running(1, Duration.ZERO)));
	}

	@AfterEach
	void stop() {
		this.feed.stop();
		this.feed.destroy();
	}

	private static Dashboard running(long id, Duration duration) {
		Instant start = Instant.parse("2026-12-22T10:00:00Z");
		ExecutionSummary execution = new ExecutionSummary(id, id, "cleanup", ExecutionState.RUNNING, start, null, duration,
				new ExecutionSummary.Node("app-1", start.plus(duration)));
		return new Dashboard(Map.of(ExecutionState.RUNNING, 1L), List.of(execution), new Page<>(List.of(execution), null),
				List.of());
	}

	private void awaitReads(int more) {
		int target = this.reads.get() + more;
		await().until(() -> this.reads.get() >= target);
	}

	@Test
	void manyConsolesCostAsMuchAsOne() {
		List<Console> consoles = IntStream.range(0, 100).mapToObj((i) -> new Console()).toList();
		long start = System.nanoTime();
		consoles.forEach(this.feed::connect);
		await().untilAsserted(() -> assertThat(consoles).allSatisfy((it) -> assertThat(it.messages).hasSize(1)));
		this.dashboard = running(2, Duration.ZERO);

		await().untilAsserted(() -> assertThat(consoles).allSatisfy((it) -> {
			assertThat(it.messages).hasSize(2);
			assertThat(it.last().get("dashboard").get("recent").get("items").get(0).get("id").asLong()).isEqualTo(2);
		}));
		long intervals = Duration.ofNanos(System.nanoTime() - start).dividedBy(Duration.ofMillis(50));
		assertThat(this.reads.get()).isLessThanOrEqualTo((int) intervals + 2);
	}

	/** Otherwise every running job would mean a message every two seconds. */
	@Test
	void passingTimeIsNotAChange() {
		Console console = new Console();
		this.feed.connect(console);
		awaitReads(2);
		this.dashboard = running(1, Duration.ofSeconds(30));
		awaitReads(3);
		assertThat(console.messages).hasSize(1);
	}

	@Test
	void doesNotReadWhenNobodyIsLooking() throws Exception {
		assertThat(this.reads).hasValue(0);
		Console console = new Console();
		this.feed.connect(console);
		awaitReads(2);
		console.gone = true;
		this.dashboard = running(2, Duration.ZERO);
		await().until(() -> this.feed.openStreams() == 0);
		Thread.sleep(200);
		int before = this.reads.get();
		Thread.sleep(300);
		assertThat(this.reads).hasValue(before);

		Console next = new Console();
		this.feed.connect(next);
		await().untilAsserted(() -> assertThat(next.messages).hasSize(1));
	}

	@Test
	void slowConsoleDelaysNobodyAndThenGetsTheNewestState() {
		Console slow = new Console();
		slow.release = new CountDownLatch(1);
		Console fast = new Console();
		this.feed.connect(slow);
		this.feed.connect(fast);
		await().untilAsserted(() -> assertThat(fast.messages).hasSize(1));
		for (int i = 2; i <= 5; i++) {
			this.dashboard = running(i, Duration.ZERO);
			int expected = i;
			await().untilAsserted(() -> assertThat(fast.messages).hasSize(expected));
		}
		slow.release.countDown();
		await().untilAsserted(() -> assertThat(slow.messages).hasSize(2));
		assertThat(slow.last().get("dashboard")).isEqualTo(fast.last().get("dashboard"));
	}

	@Test
	void aConsoleGetsDataWhileOthersDoNotRead() {
		for (int i = 0; i < 50; i++) {
			this.feed.connect(stuck());
		}
		Console console = new Console();
		this.feed.connect(console);
		await().untilAsserted(() -> assertThat(console.messages).hasSize(1));
	}

	@Test
	void cutsOffAConsoleThatDoesNotRead() {
		this.feed.destroy();
		this.feed = feed(new LiveFeed.Timing(Duration.ofMillis(50), LONG, LONG, Duration.ofMillis(200)), 2);
		this.feed.connect(stuck());
		Console console = new Console();
		this.feed.connect(console);
		await().until(() -> this.feed.openStreams() == 1);
		assertThat(console.closed).isFalse();
	}

	/** Not every server ends a write when its thread is interrupted. */
	@Test
	void consolesThatCannotBeCutOffDoNotDelayTheOthers() {
		this.feed.destroy();
		this.feed = feed(new LiveFeed.Timing(Duration.ofMillis(50), LONG, LONG, Duration.ofMillis(100)), 200);
		List<Console> deaf = IntStream.range(0, 70).mapToObj((i) -> stuck()).toList();
		deaf.forEach((it) -> {
			it.deaf = true;
			this.feed.connect(it);
		});
		Console console = new Console();
		this.feed.connect(console);
		await().until(() -> deaf.stream().allMatch((it) -> it.interrupted));

		for (int i = 2; i <= 5; i++) {
			this.dashboard = running(i, Duration.ZERO);
			assertThat(this.feed.current().stale()).isFalse();
			int expected = i;
			await().untilAsserted(() -> assertThat(console.messages).hasSize(expected));
		}

		deaf.forEach((it) -> it.release.countDown());
		await().until(() -> this.feed.openStreams() == 1);
		assertThat(deaf).as("closed after the message they were stuck on")
			.allSatisfy((it) -> assertThat(it.messages).hasSize(1));
	}

	@Test
	void aClosedConsoleKeepsItsPlaceUntilItsThreadIsFree() {
		this.feed.destroy();
		this.feed = feed(LONG, LONG, 1);
		Console slow = stuck();
		LiveFeed.Client client = this.feed.connect(slow);
		await().until(() -> slow.sending);
		client.close();
		assertThat(this.feed.openStreams()).isEqualTo(1);
		assertThatExceptionOfType(ApiException.class).isThrownBy(() -> this.feed.connect(new Console()));

		slow.release.countDown();
		await().until(() -> this.feed.openStreams() == 0);
		assertThat(slow.closed).isTrue();
	}

	@Test
	void saysThatTheDatabaseIsDownAndThatItIsBack() {
		Console console = new Console();
		this.feed.connect(console);
		await().untilAsserted(() -> assertThat(console.messages).hasSize(1));
		this.databaseIsDown = true;
		await().untilAsserted(() -> assertThat(console.messages).hasSize(2));
		assertThat(console.last().get("stale").asBoolean()).isTrue();
		assertThat(console.last().get("dashboard").isNull()).isTrue();
		assertThatExceptionOfType(ApiException.class).isThrownBy(() -> this.feed.current());
		assertThatExceptionOfType(ApiException.class).isThrownBy(() -> this.feed.jobs());

		this.databaseIsDown = false;
		await().untilAsserted(() -> assertThat(console.messages).hasSize(3));
		assertThat(console.last().get("stale").asBoolean()).isFalse();
		assertThat(console.last().get("dashboard").get("counts").get("RUNNING").asInt()).isEqualTo(1);
	}

	@Test
	void jobsComeFromTheSameSnapshot() {
		this.feed = new LiveFeed(() -> {
			this.reads.incrementAndGet();
			return this.dashboard;
		}, Clock.systemUTC(), new LiveFeed.Timing(LONG, LONG, LONG, LONG));
		this.feed.current();
		assertThat(this.feed.jobs()).isEqualTo(this.dashboard.jobs());
		assertThat(this.reads).as("the history is read once").hasValue(1);
	}

	/** Otherwise the open consoles would take every thread of the application. */
	@Test
	void requestDoesNotWaitForAHangingDatabase() {
		CountDownLatch answer = new CountDownLatch(1);
		LiveFeed hanging = new LiveFeed(() -> {
			try {
				answer.await();
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
			return this.dashboard;
		}, Clock.systemUTC());
		try {
			assertTimeoutPreemptively(Duration.ofSeconds(8), () -> assertThatExceptionOfType(ApiException.class)
				.isThrownBy(hanging::current)
				.withMessageContaining("does not answer"));
			answer.countDown();
			assertThat(hanging.current().dashboard()).isNotNull();
		}
		finally {
			hanging.destroy();
		}
	}

	@Test
	void givesASignOfLifeAndEndsOldStreams() {
		this.feed = feed(Duration.ofMillis(100), Duration.ofMillis(600));
		Console console = new Console();
		this.feed.connect(console);
		await().untilAsserted(() -> assertThat(console.messages).hasSizeGreaterThan(2));
		assertThat(console.last().get("dashboard").isNull()).isTrue();
		assertThat(console.last().get("stale").asBoolean()).isFalse();
		await().until(() -> console.closed);
	}

	@Test
	void stopEndsEveryStream() {
		Console console = new Console();
		this.feed.connect(console);
		this.feed.stop();
		await().until(() -> console.closed);
		Console late = new Console();
		this.feed.connect(late);
		await().until(() -> late.closed);
		assertThatExceptionOfType(ApiException.class).isThrownBy(() -> this.feed.stream());
	}

	/** The browser may leave while the stream is being opened. */
	@Test
	void doesNotReadForARequestThatEndedAtOnce() throws Exception {
		ServerResponse.SseBuilder sse = mock(ServerResponse.SseBuilder.class);
		given(sse.onComplete(any())).willAnswer((call) -> {
			call.getArgument(0, Runnable.class).run();
			return sse;
		});
		this.feed.open(sse);
		Thread.sleep(300);
		assertThat(this.reads).hasValue(0);
	}

	@ParameterizedTest
	@ValueSource(classes = { IOException.class, IllegalStateException.class, StackOverflowError.class })
	void aFailedSendEndsTheStream(Class<? extends Throwable> problem) throws Exception {
		LiveFeed.Connection connection = mock(LiveFeed.Connection.class);
		willThrow(problem).given(connection).send(anyString());
		this.feed.connect(connection);
		await().dontCatchUncaughtExceptions().until(() -> this.feed.openStreams() == 0);
		then(connection).should().close();
	}

	@Test
	void aConsoleIsClosedIfThereAreNoMoreThreads() {
		Console first = stuck();
		this.feed.connect(first);
		await().until(() -> first.sending);
		ThreadPoolExecutor senders = (ThreadPoolExecutor) ReflectionTestUtils.getField(this.feed, "senders");
		senders.setThreadFactory((task) -> {
			throw new OutOfMemoryError("unable to create native thread");
		});
		Console second = new Console();
		this.feed.connect(second);
		await().until(() -> second.closed);
		assertThat(this.feed.openStreams()).isEqualTo(1);
		first.release.countDown();
		await().untilAsserted(() -> assertThat(first.messages).hasSize(1));
	}

	@Test
	void rejectsClientsAboveLimitUntilOneLeaves() {
		this.feed.destroy();
		this.feed = feed(LONG, LONG, 2);
		LiveFeed.Client first = this.feed.connect(new Console());
		Console second = new Console();
		this.feed.connect(second);
		assertThat(this.feed.openStreams()).isEqualTo(2);

		assertThatExceptionOfType(ApiException.class).isThrownBy(() -> this.feed.connect(new Console()))
			.extracting(ApiException::status)
			.isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);
		assertThatExceptionOfType(ApiException.class).isThrownBy(() -> this.feed.stream())
			.extracting(ApiException::status)
			.isEqualTo(HttpStatus.SERVICE_UNAVAILABLE);

		first.close();
		await().until(() -> this.feed.openStreams() == 1);
		this.feed.connect(new Console());
		assertThat(this.feed.openStreams()).isEqualTo(2);

		second.gone = true;
		this.dashboard = running(2, Duration.ZERO);
		await().until(() -> this.feed.openStreams() == 1);
		this.feed.connect(new Console());
		assertThat(this.feed.openStreams()).isEqualTo(2);
	}

	@Test
	void concurrentConnectsStayWithinLimit() throws Exception {
		this.feed.destroy();
		int limit = 5;
		int callers = 30;
		this.feed = feed(LONG, LONG, limit);
		CountDownLatch start = new CountDownLatch(1);
		CountDownLatch done = new CountDownLatch(callers);
		AtomicInteger accepted = new AtomicInteger();
		AtomicInteger rejected = new AtomicInteger();
		for (int i = 0; i < callers; i++) {
			new Thread(() -> {
				try {
					start.await();
					this.feed.connect(new Console());
					accepted.incrementAndGet();
				}
				catch (ApiException ex) {
					if (ex.status() == HttpStatus.SERVICE_UNAVAILABLE) {
						rejected.incrementAndGet();
					}
				}
				catch (InterruptedException ex) {
					Thread.currentThread().interrupt();
				}
				finally {
					done.countDown();
				}
			}).start();
		}
		start.countDown();
		assertThat(done.await(10, TimeUnit.SECONDS)).isTrue();
		assertThat(accepted).hasValue(limit);
		assertThat(rejected).hasValue(callers - limit);
		assertThat(this.feed.openStreams()).isEqualTo(limit);
	}

	private static Console stuck() {
		Console console = new Console();
		console.release = new CountDownLatch(1);
		return console;
	}

	private static final class Console implements LiveFeed.Connection {

		private final List<String> messages = new CopyOnWriteArrayList<>();

		private volatile CountDownLatch release = new CountDownLatch(0);

		private volatile boolean sending;

		private volatile boolean deaf;

		private volatile boolean interrupted;

		private volatile boolean gone;

		private volatile boolean closed;

		@Override
		public void send(String message) throws IOException {
			this.sending = true;
			while (this.release.getCount() > 0) {
				if (!this.deaf && Thread.interrupted()) {
					throw new IOException("Interrupted");
				}
				try {
					this.release.await();
				}
				catch (InterruptedException ex) {
					// Tomcat goes on in the same way.
					this.interrupted = true;
				}
			}
			if (this.gone) {
				throw new IOException("Broken pipe");
			}
			this.messages.add(message);
		}

		@Override
		public void close() {
			this.closed = true;
		}

		private JsonNode last() {
			return JsonMapper.shared().readTree(this.messages.get(this.messages.size() - 1));
		}

	}

}
