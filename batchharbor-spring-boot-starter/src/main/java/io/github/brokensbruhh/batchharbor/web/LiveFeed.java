package io.github.brokensbruhh.batchharbor.web;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import io.github.brokensbruhh.batchharbor.query.Dashboard;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;
import org.jspecify.annotations.Nullable;

import org.springframework.beans.factory.DisposableBean;
import org.springframework.context.SmartLifecycle;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.HttpStatusCode;
import org.springframework.util.MultiValueMap;
import org.springframework.web.servlet.ModelAndView;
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

	static final String LOST_DATABASE = "BatchHarbor cannot read the database, see the application log";

	private static final int MAX_CLIENTS = 200;

	/** Cap DB polling duty cycle to at most 10% (rest = 9x query time). */
	private static final int REST_FACTOR = 9;

	/** Upper bound on backoff between polls when DB queries stall. */
	private static final Duration MAX_REST = Duration.ofSeconds(10);

	/** Bound fallback /dashboard wait time so slow DB queries cannot exhaust HTTP threads. */
	private static final Duration MAX_WAIT = Duration.ofSeconds(3);

	/** How long a shutdown waits for the messages that are being sent. */
	private static final Duration LAST_SEND = Duration.ofSeconds(1);

	/** For all stuck clients together. Tomcat needs less than a millisecond for each of them. */
	private static final Duration INTERRUPT_TIME = Duration.ofMillis(50);

	private final Supplier<Dashboard> source;

	private final Clock clock;

	private final Timing timing;

	private final int maxClients;

	private final AtomicInteger activeClients = new AtomicInteger();

	private final Set<Client> clients = ConcurrentHashMap.newKeySet();

	/** The only thread that reads the database and decides what to send. */
	private final ScheduledThreadPoolExecutor poller = new ScheduledThreadPoolExecutor(1, threads("batchharbor-live"));

	/** A client never has more than one task here, and one more interrupts the stuck clients. */
	private final ThreadPoolExecutor senders = new ThreadPoolExecutor(0, Integer.MAX_VALUE, 30, TimeUnit.SECONDS,
			new SynchronousQueue<>(), numberedThreads("batchharbor-live-send"));

	private volatile boolean stopped;

	// Only the poller thread uses the fields below.

	private boolean polling;

	/** Grows with every change. */
	private long version;

	private boolean failed;

	private @Nullable Object fingerprint;

	private @Nullable String dashboard;

	private List<ExecutionSummary> jobs = List.of();

	private long readAt;

	private long readNanos;

	public LiveFeed(Supplier<Dashboard> source, Clock clock) {
		this(source, clock, new Timing(Duration.ofSeconds(2), Duration.ofSeconds(5), Duration.ofMinutes(5),
				Duration.ofSeconds(10)), MAX_CLIENTS);
	}

	LiveFeed(Supplier<Dashboard> source, Clock clock, Timing timing) {
		this(source, clock, timing, MAX_CLIENTS);
	}

	LiveFeed(Supplier<Dashboard> source, Clock clock, Timing timing, int maxClients) {
		this.source = source;
		this.clock = clock;
		this.timing = timing;
		this.maxClients = maxClients;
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

	private static ThreadFactory numberedThreads(String prefix) {
		AtomicInteger counter = new AtomicInteger();
		return (task) -> {
			Thread thread = new Thread(task, prefix + "-" + counter.incrementAndGet());
			thread.setDaemon(true);
			return thread;
		};
	}

	/** Opens an SSE stream pushing the initial dashboard snapshot and subsequent changes. */
	ServerResponse stream() {
		if (!tryReserveSlot()) {
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Live updates are not available now");
		}
		AtomicBoolean handedOff = new AtomicBoolean();
		ServerResponse sseResponse;
		try {
			// The timeout is only a safety net, streams end earlier.
			sseResponse = ServerResponse.sse((sse) -> {
				handedOff.set(true);
				open(sse);
			}, this.timing.maxAge().multipliedBy(2));
		}
		catch (Throwable ex) {
			if (handedOff.compareAndSet(false, true)) {
				this.activeClients.decrementAndGet();
			}
			throw ex;
		}
		return new ReservedStreamResponse(sseResponse, handedOff);
	}

	void open(ServerResponse.SseBuilder sse) {
		Client client = new Client(new SseConnection(sse));
		// Before the callbacks: they remove the client if the request ends at once.
		this.clients.add(client);
		try {
			sse.onComplete(client::requestEnded);
			sse.onTimeout(client::close);
			sse.onError((ex) -> client.requestEnded());
			attach(client);
		}
		catch (Throwable ex) {
			client.requestEnded();
			throw ex;
		}
	}

	/** Returns the current shared snapshot for polling fallback clients. */
	ApiModel.Update current() {
		return refreshed(this::message);
	}

	/** Returns the latest execution of every job from the same snapshot. */
	List<ExecutionSummary> jobs() {
		return refreshed(() -> this.jobs);
	}

	private <T> T refreshed(Supplier<T> source) {
		Future<Optional<T>> answer = this.poller.submit(() -> {
			refresh();
			return this.failed ? Optional.empty() : Optional.of(source.get());
		});
		try {
			return answer.get(MAX_WAIT.toMillis(), TimeUnit.MILLISECONDS)
				.orElseThrow(() -> new ApiException(HttpStatus.SERVICE_UNAVAILABLE, LOST_DATABASE));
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

	public int openStreams() {
		return this.activeClients.get();
	}

	Client connect(Connection connection) {
		if (!tryReserveSlot()) {
			if (this.stopped) {
				Client client = new Client(connection);
				client.released = true;
				client.close();
				return client;
			}
			throw new ApiException(HttpStatus.SERVICE_UNAVAILABLE, "Live updates are not available now");
		}
		Client client = new Client(connection);
		this.clients.add(client);
		attach(client);
		return client;
	}

	private void attach(Client client) {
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
	}

	private boolean tryReserveSlot() {
		while (true) {
			if (this.stopped) {
				return false;
			}
			int current = this.activeClients.get();
			if (current >= this.maxClients) {
				return false;
			}
			if (this.activeClients.compareAndSet(current, current + 1)) {
				if (this.stopped) {
					this.activeClients.decrementAndGet();
					return false;
				}
				return true;
			}
		}
	}

	private void poll() {
		this.polling = !this.clients.isEmpty();
		if (!this.polling) {
			return;
		}
		try {
			refresh();
			this.clients.forEach(this::serve);
			disconnectStuckClients();
		}
		finally {
			if (!this.stopped && !this.poller.isShutdown()) {
				long rest = Math.min(REST_FACTOR * this.readNanos, MAX_REST.toNanos());
				long delay = Math.max(this.timing.interval().toNanos(), rest);
				try {
					this.poller.schedule(this::poll, delay, TimeUnit.NANOSECONDS);
				}
				catch (RejectedExecutionException ex) {
					// Shutting down.
					this.polling = false;
				}
			}
			else {
				this.polling = false;
			}
		}
	}

	private void refresh() {
		long start = System.nanoTime();
		if (this.version > 0 && start - this.readAt < this.timing.interval().toNanos() / 2) {
			return;
		}
		try {
			Dashboard read = this.source.get();
			this.jobs = read.jobs();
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
			ExecutionSummary.Node node = it.node();
			boolean silent = it.state() == ExecutionState.STUCK && it.endedAt() == null;
			Object shown = (node == null || silent) ? node : node.hostName();
			return new Row(it.id(), it.state(), it.startedAt(), it.endedAt(), shown);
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
		else if (now - client.offeredAt() > this.timing.idle().toNanos() && !client.isSending()) {
			// Send an empty update so proxies stay open and the UI keeps its clock offset.
			client.offer(new ApiModel.Update(this.clock.instant(), this.failed, null));
		}
	}

	/** On another thread, because a server may ignore the interrupts and the poller has to go on. */
	private void disconnectStuckClients() {
		long now = System.nanoTime();
		List<Client> stuck = this.clients.stream().filter((it) -> it.isStuck(now)).toList();
		if (!stuck.isEmpty()) {
			stuck.forEach(Client::close);
			this.senders.execute(() -> interrupt(stuck, INTERRUPT_TIME));
		}
	}

	/**
	 * Ends the writes to browsers that do not read. A single interrupt is not enough: Tomcat
	 * ignores it while it waits and fails only if the thread is interrupted again before the next
	 * attempt to write.
	 */
	private static void interrupt(Collection<Client> clients, Duration limit) {
		List<Client> stuck = new ArrayList<>(clients);
		long start = System.nanoTime();
		do {
			stuck.removeIf((it) -> !it.interruptSender());
			Thread.onSpinWait();
		}
		while (!stuck.isEmpty() && System.nanoTime() - start < limit.toNanos());
	}

	@Override
	public void start() {
		this.stopped = false;
	}

	/** The web server stops next and waits for every open request. */
	@Override
	public void stop() {
		this.stopped = true;
		this.clients.forEach(Client::close);
		long start = System.nanoTime();
		try {
			while (!this.clients.isEmpty() && System.nanoTime() - start < LAST_SEND.toNanos()) {
				Thread.sleep(10);
			}
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
		interrupt(this.clients, LAST_SEND);
	}

	@Override
	public boolean isRunning() {
		return !this.stopped;
	}

	@Override
	public void destroy() {
		this.poller.shutdownNow();
		this.senders.shutdown();
		try {
			this.senders.awaitTermination(1, TimeUnit.SECONDS);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
		this.senders.shutdownNow();
	}

	/**
	 * @param interval base delay between DB polls
	 * @param idle max silence before sending a keepalive event
	 * @param maxAge max stream lifetime before forcing reconnect and re-auth
	 * @param maxSend how long a client may take one message
	 */
	record Timing(Duration interval, Duration idle, Duration maxAge, Duration maxSend) {
	}

	private record Row(long id, ExecutionState state, @Nullable Object startedAt, @Nullable Object endedAt,
			@Nullable Object node) {
	}

	private enum StepType {

		SEND, CLOSE, DONE

	}

	private record Step(StepType type, ApiModel.@Nullable Update message) {

		private static final Step CLOSE = new Step(StepType.CLOSE, null);

		private static final Step DONE = new Step(StepType.DONE, null);

		private static Step send(ApiModel.Update message) {
			return new Step(StepType.SEND, message);
		}

	}

	private final class ReservedStreamResponse implements ServerResponse {

		private final ServerResponse delegate;

		private final AtomicBoolean handedOff;

		private ReservedStreamResponse(ServerResponse delegate, AtomicBoolean handedOff) {
			this.delegate = delegate;
			this.handedOff = handedOff;
		}

		@Override
		public HttpStatusCode statusCode() {
			return this.delegate.statusCode();
		}

		@Override
		public HttpHeaders headers() {
			return this.delegate.headers();
		}

		@Override
		public MultiValueMap<String, Cookie> cookies() {
			return this.delegate.cookies();
		}

		@Override
		public @Nullable ModelAndView writeTo(HttpServletRequest request, HttpServletResponse response, Context context)
				throws ServletException, IOException {
			try {
				return this.delegate.writeTo(request, response, context);
			}
			finally {
				if (this.handedOff.compareAndSet(false, true)) {
					LiveFeed.this.activeClients.decrementAndGet();
				}
			}
		}

	}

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

		private @Nullable Thread sender;

		private long sendingSince;

		private boolean closing;

		private boolean closed;

		private boolean released;

		private Client(Connection connection) {
			this.connection = connection;
		}

		private synchronized boolean isSending() {
			return this.sending;
		}

		private synchronized long offeredAt() {
			return this.offeredAt;
		}

		private void offer(ApiModel.Update message) {
			boolean closeConnection;
			synchronized (this) {
				if (this.closing || this.closed) {
					return;
				}
				this.offeredAt = System.nanoTime();
				this.next = message;
				closeConnection = scheduleSendLocked();
			}
			if (closeConnection) {
				closeConnectionQuietly();
			}
		}

		void close() {
			boolean closeConnection;
			synchronized (this) {
				if (this.closing || this.closed) {
					return;
				}
				this.next = null;
				this.closing = true;
				closeConnection = scheduleSendLocked();
			}
			if (closeConnection) {
				closeConnectionQuietly();
			}
		}

		private synchronized void requestEnded() {
			this.next = null;
			this.closing = true;
			this.closed = true;
			if (!this.sending) {
				release();
			}
		}

		private synchronized boolean isStuck(long now) {
			return this.sender != null && now - this.sendingSince > LiveFeed.this.timing.maxSend().toNanos();
		}

		/** @return false if its thread is free */
		private synchronized boolean interruptSender() {
			if (this.sender == null) {
				return false;
			}
			this.sender.interrupt();
			return true;
		}

		private boolean scheduleSendLocked() {
			if (this.sending) {
				return false;
			}
			this.sending = true;
			try {
				LiveFeed.this.senders.execute(this::sendAll);
				return false;
			}
			catch (RejectedExecutionException | OutOfMemoryError ex) {
				// Shutting down, or the system gives no more threads.
				this.sending = false;
				this.closing = true;
				this.closed = true;
				release();
				return true;
			}
		}

		private void sendAll() {
			try {
				while (true) {
					Step step = nextStep();
					switch (step.type()) {
						case SEND -> this.connection.send(JsonResponses.MAPPER.writeValueAsString(step.message()));
						case CLOSE -> {
							finish();
							return;
						}
						case DONE -> {
							return;
						}
					}
				}
			}
			catch (IOException | RuntimeException ex) {
				logger.debug("SSE client disconnected", ex);
				finish();
			}
			catch (Error ex) {
				finish();
				throw ex;
			}
		}

		private synchronized Step nextStep() {
			this.sender = Thread.currentThread();
			this.sendingSince = System.nanoTime();
			if (this.next != null) {
				ApiModel.Update message = this.next;
				this.next = null;
				return Step.send(message);
			}
			if (this.closing && !this.closed) {
				this.closed = true;
				return Step.CLOSE;
			}
			this.sender = null;
			this.sending = false;
			if (this.closed) {
				release();
			}
			return Step.DONE;
		}

		private void finish() {
			try {
				closeConnectionQuietly();
			}
			finally {
				synchronized (this) {
					this.next = null;
					this.closing = true;
					this.closed = true;
					this.sender = null;
					this.sending = false;
					release();
				}
			}
		}

		/** Not before the thread leaves: a stuck one would no longer count. */
		private void release() {
			if (!this.released) {
				this.released = true;
				LiveFeed.this.clients.remove(this);
				LiveFeed.this.activeClients.decrementAndGet();
			}
		}

		private void closeConnectionQuietly() {
			try {
				this.connection.close();
			}
			catch (RuntimeException ex) {
				logger.debug("SSE close failed", ex);
			}
		}

	}

}
