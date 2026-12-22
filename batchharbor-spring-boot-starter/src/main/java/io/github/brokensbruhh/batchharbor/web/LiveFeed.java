package io.github.brokensbruhh.batchharbor.web;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

import io.github.brokensbruhh.batchharbor.query.Dashboard;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.function.ServerResponse;

/**
 * Broadcasts dashboard snapshots to connected SSE clients using a single shared DB poller that
 * runs only while at least one client is connected.
 * <p>
 * Implements {@link SmartLifecycle} in the default phase so open SSE streams close before the
 * servlet container shuts down.
 */
public class LiveFeed implements SmartLifecycle, DisposableBean {

	private static final Log logger = LogFactory.getLog(LiveFeed.class);

	private static final int MAX_CLIENTS = 200;

	/** Cap DB polling duty cycle to at most 10% (rest = 9x query time). */
	private static final int REST_FACTOR = 9;

	/** Upper bound on backoff between polls when DB queries stall. */
	private static final Duration MAX_REST = Duration.ofSeconds(10);

	/** Bound fallback /dashboard wait time so slow DB queries cannot exhaust HTTP threads. */
	private static final Duration MAX_WAIT = Duration.ofSeconds(3);

	private final Supplier<Dashboard> source;

	private final Clock clock;

	private final Timing timing;

	private final Set<Client> clients = ConcurrentHashMap.newKeySet();

	/** The only thread that reads the database and decides what to send. */
	private final ScheduledThreadPoolExecutor poller = new ScheduledThreadPoolExecutor(1, threads("batchharbor-live"));

	/** Dedicated thread per active send so a slow client cannot block others. */
	private final ExecutorService senders = Executors.newCachedThreadPool(threads("batchharbor-live-send"));

	private volatile boolean stopped;

	// Only the poller thread uses the fields below.

	private boolean polling;

	/** Grows with every change. */
	private long version;

	private boolean failed;

	private @Nullable Object fingerprint;

	private @Nullable String dashboard;

	private long readAt;

	private long readNanos;

	public LiveFeed(Supplier<Dashboard> source, Clock clock) {
		this(source, clock, new Timing(Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofMinutes(5)));
	}

	LiveFeed(Supplier<Dashboard> source, Clock clock, Timing timing) {
		this.source = source;
		this.clock = clock;
		this.timing = timing;
		this.poller.setKeepAliveTime(30, TimeUnit.SECONDS);
		this.poller.allowCoreThreadTimeOut(true);
	}

	private static ThreadFactory threads(String name) {
		return (task) -> {
			Thread thread = new Thread(task, name);
			thread.setDaemon(true);
			return thread;
		};
	}

	/** Opens an SSE stream pushing the initial dashboard snapshot and subsequent changes. */
	ServerResponse stream() {
		if (this.stopped || this.clients.size() >= MAX_CLIENTS) {
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Live updates are not available now");
		}
		// The timeout is only a safety net, streams end earlier.
		return ServerResponse.sse((sse) -> {
			Client client = connect(new SseConnection(sse));
			// Also comes after an error and a timeout.
			sse.onComplete(() -> this.clients.remove(client));
		}, this.timing.maxAge().multipliedBy(2));
	}

	/** Returns the current shared snapshot for polling fallback clients. */
	ApiModel.Update current() {
		Future<ApiModel.Update> answer = this.poller.submit(() -> {
			refresh();
			return message();
		});
		try {
			ApiModel.Update update = answer.get(MAX_WAIT.toMillis(), TimeUnit.MILLISECONDS);
			if (update.stale()) {
				throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE,
						"BatchHarbor cannot read the database, see the application log");
			}
			return update;
		}
		catch (TimeoutException ex) {
			answer.cancel(false);
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "The database does not answer");
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			throw new IllegalStateException(ex);
		}
		catch (ExecutionException ex) {
			throw new IllegalStateException(ex.getCause());
		}
	}

	int openStreams() {
		return this.clients.size();
	}

	Client connect(Connection connection) {
		Client client = new Client(connection);
		this.clients.add(client);
		try {
			this.poller.execute(() -> {
				if (this.polling) {
					serve(client);
				}
				else {
					poll();
				}
			});
		}
		catch (RejectedExecutionException ex) {
			client.close();
		}
		if (this.stopped) {
			client.close();
		}
		return client;
	}

	private void poll() {
		this.polling = !this.clients.isEmpty();
		if (!this.polling) {
			return;
		}
		try {
			refresh();
			this.clients.forEach(this::serve);
		}
		finally {
			long rest = Math.min(REST_FACTOR * this.readNanos, MAX_REST.toNanos());
			long delay = Math.max(this.timing.interval().toNanos(), rest);
			this.poller.schedule(this::poll, delay, TimeUnit.NANOSECONDS);
		}
	}

	private void refresh() {
		long start = System.nanoTime();
		if (this.version > 0 && start - this.readAt < this.timing.interval().toNanos() / 2) {
			return;
		}
		try {
			Dashboard read = this.source.get();
			Object newFingerprint = fingerprint(read);
			if (this.failed || !newFingerprint.equals(this.fingerprint)) {
				this.dashboard = JsonResponses.MAPPER.writeValueAsString(ApiModel.Dashboard.of(read));
				this.fingerprint = newFingerprint;
				this.version++;
			}
			this.failed = false;
		}
		catch (RuntimeException ex) {
			if (!this.failed) {
				logger.error("BatchHarbor could not read the database", ex);
				this.version++;
			}
			this.failed = true;
		}
		this.readAt = System.nanoTime();
		this.readNanos = this.readAt - start;
	}

	/** Everything the console shows, except what it counts by itself from the clock. */
	private static Object fingerprint(Dashboard dashboard) {
		return Arrays.asList(dashboard.counts(), rows(dashboard.jobs()), rows(dashboard.recent().items()),
				dashboard.recent().nextCursor(), rows(dashboard.stuck()));
	}

	private static List<Row> rows(List<ExecutionSummary> executions) {
		return executions.stream().map((it) -> {
			// Ignore routine heartbeat timestamp updates on live nodes.
			Object node = (it.node() == null || it.state() == ExecutionState.STUCK) ? it.node() : it.node().hostName();
			return new Row(it.id(), it.state(), it.startedAt(), it.endedAt(), node);
		}).toList();
	}

	private ApiModel.Update message() {
		return new ApiModel.Update(this.clock.instant(), this.failed, this.failed ? null : this.dashboard);
	}

	private void serve(Client client) {
		long now = System.nanoTime();
		if (now - client.connectedAt > this.timing.maxAge().toNanos()) {
			// Close stream so the client reconnects and re-validates session/roles.
			client.close();
		}
		else if (client.version != this.version) {
			client.version = this.version;
			client.offer(message());
		}
		else if (now - client.offeredAt > this.timing.idle().toNanos() && !client.isSending()) {
			// Send keepalive comment/ping to prevent proxy idle timeouts.
			client.offer(new ApiModel.Update(this.clock.instant(), this.failed, null));
		}
	}

	@Override
	public void start() {
		this.stopped = false;
	}

	@Override
	public void stop() {
		this.stopped = true;
		this.clients.forEach(Client::close);
	}

	@Override
	public boolean isRunning() {
		return !this.stopped;
	}

	@Override
	public void destroy() {
		this.poller.shutdownNow();
		this.senders.shutdown();
	}

	/**
	 * @param interval base delay between DB polls
	 * @param idle max silence before sending a keepalive event
	 * @param maxAge max stream lifetime before forcing reconnect and re-auth
	 */
	record Timing(Duration interval, Duration idle, Duration maxAge) {
	}

	private record Row(long id, ExecutionState state, @Nullable Object startedAt, @Nullable Object endedAt,
			@Nullable Object node) {
	}

	/** Transport abstraction for a single connected client. */
	interface Connection {

		void send(String message) throws IOException;

		void close();

	}

	private record SseConnection(ServerResponse.SseBuilder sse) implements Connection {

		@Override
		public void send(String message) throws IOException {
			this.sse.data(message);
		}

		@Override
		public void close() {
			this.sse.complete();
		}

	}

	/** Connected SSE client; slow consumers drop intermediate updates and receive only the latest. */
	final class Client {

		private final Connection connection;

		private final long connectedAt = System.nanoTime();

		private long offeredAt = this.connectedAt;

		private long version = -1;

		private ApiModel.@Nullable Update next;

		private boolean sending;

		private boolean closing;

		private Client(Connection connection) {
			this.connection = connection;
		}

		private synchronized boolean isSending() {
			return this.sending;
		}

		private synchronized void offer(ApiModel.Update message) {
			this.offeredAt = System.nanoTime();
			this.next = message;
			send();
		}

		private synchronized void close() {
			LiveFeed.this.clients.remove(this);
			this.closing = true;
			send();
		}

		private void send() {
			if (!this.sending) {
				this.sending = true;
				LiveFeed.this.senders.execute(this::sendAll);
			}
		}

		private void sendAll() {
			try {
				for (ApiModel.Update message = takeNext(); message != null; message = takeNext()) {
					this.connection.send(JsonResponses.MAPPER.writeValueAsString(message));
				}
				if (isClosing()) {
					this.connection.close();
				}
			}
			catch (IOException | RuntimeException ex) {
				// The console is closed. The server ends the request by itself.
				logger.debug("SSE client disconnected", ex);
				LiveFeed.this.clients.remove(this);
			}
		}

		private synchronized ApiModel.@Nullable Update takeNext() {
			ApiModel.Update message = this.next;
			this.next = null;
			if (message == null) {
				this.sending = this.closing;
			}
			return message;
		}

		private synchronized boolean isClosing() {
			return this.closing;
		}

	}

}
