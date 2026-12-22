package io.github.brokensbruhh.batchharbor.web;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.CookieManager;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import org.jspecify.annotations.Nullable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

/**
 * Calls the console over real HTTP.
 */
class ConsoleClient {

	private final HttpClient http = HttpClient.newBuilder().cookieHandler(new CookieManager()).build();

	private final String baseUrl;

	private final @Nullable String authorization;

	ConsoleClient(int port, String path) {
		this("http://localhost:" + port + path, null);
	}

	private ConsoleClient(String baseUrl, @Nullable String authorization) {
		this.baseUrl = baseUrl;
		this.authorization = authorization;
	}

	/** The same console, but as this user. The password is the same as the name. */
	ConsoleClient as(String user) {
		return new ConsoleClient(this.baseUrl, "Basic "
				+ Base64.getEncoder().encodeToString((user + ":" + user).getBytes(StandardCharsets.UTF_8)));
	}

	HttpResponse<String> send(String method, String path) throws IOException, InterruptedException {
		return send(method, path, "");
	}

	HttpResponse<String> send(String method, String path, String body, String... headers)
			throws IOException, InterruptedException {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(this.baseUrl + path))
			.method(method, HttpRequest.BodyPublishers.ofString(body));
		if (this.authorization != null) {
			request.header("Authorization", this.authorization);
		}
		if (headers.length > 0) {
			request.headers(headers);
		}
		return this.http.send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	HttpResponse<String> get(String path) throws IOException, InterruptedException {
		return send("GET", path);
	}

	JsonNode json(String path) throws IOException, InterruptedException {
		return parse(get(path));
	}

	static JsonNode parse(HttpResponse<String> response) {
		return JsonMapper.shared().readTree(response.body());
	}

	/** Opens a live stream. */
	Stream stream(String path) throws IOException, InterruptedException {
		HttpRequest.Builder request = HttpRequest.newBuilder(URI.create(this.baseUrl + path));
		if (this.authorization != null) {
			request.header("Authorization", this.authorization);
		}
		return new Stream(this.http.send(request.build(), HttpResponse.BodyHandlers.ofLines()));
	}

	/** Messages of an open stream. */
	static final class Stream implements AutoCloseable {

		private final HttpResponse<java.util.stream.Stream<String>> response;

		private final BlockingQueue<String> messages = new LinkedBlockingQueue<>();

		private final CountDownLatch end = new CountDownLatch(1);

		private Stream(HttpResponse<java.util.stream.Stream<String>> response) {
			this.response = response;
			Thread reader = new Thread(() -> {
				try {
					response.body()
						.filter((line) -> line.startsWith("data:"))
						.forEach((line) -> this.messages.add(line.substring("data:".length())));
				}
				catch (UncheckedIOException ex) {
					this.messages.add("{\"broken\": true}");
				}
				this.end.countDown();
			});
			reader.setDaemon(true);
			reader.start();
		}

		HttpResponse<?> response() {
			return this.response;
		}

		JsonNode next() throws InterruptedException {
			String message = this.messages.poll(10, TimeUnit.SECONDS);
			if (message == null) {
				throw new AssertionError("No message in 10 seconds");
			}
			return JsonMapper.shared().readTree(message);
		}

		boolean awaitEnd(long timeout, TimeUnit unit) throws InterruptedException {
			return this.end.await(timeout, unit);
		}

		@Override
		public void close() {
			this.response.body().close();
		}

	}

}
