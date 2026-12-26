package io.github.brokensbruhh.batchharbor.web;

import java.nio.charset.StandardCharsets;
import java.time.DateTimeException;
import java.util.function.Function;

import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import org.jspecify.annotations.Nullable;

import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.function.ServerRequest;

/**
 * Reads request parameters and explains which one is wrong.
 */
final class RequestParams {

	private static final int DEFAULT_PAGE_SIZE = 50;

	private RequestParams() {
	}

	static int pageSize(ServerRequest request) {
		Integer size = param(request, "size", Integer::valueOf, null);
		if (size == null) {
			return DEFAULT_PAGE_SIZE;
		}
		if (size < 1 || size > ExecutionQueryRepository.MAX_PAGE_SIZE) {
			throw new ApiException(HttpStatus.BAD_REQUEST,
					"Parameter 'size' must be between 1 and " + ExecutionQueryRepository.MAX_PAGE_SIZE);
		}
		return size;
	}

	static long pathId(ServerRequest request) {
		return convert("id", request.pathVariable("id"), Long::valueOf);
	}

	static <T> @Nullable T param(ServerRequest request, String name, Function<String, T> converter,
			@Nullable T defaultValue) {
		return request.param(name)
			.filter((value) -> !value.isBlank())
			.map((value) -> convert(name, value, converter))
			.orElse(defaultValue);
	}

	static <T> T convert(String name, String value, Function<String, T> converter) {
		try {
			if (!isStorable(value)) {
				throw new IllegalArgumentException("Not a text");
			}
			return converter.apply(value);
		}
		catch (IllegalArgumentException | DateTimeException ex) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "Parameter '" + name + "' has an invalid value");
		}
	}

	/** PostgreSQL fails on NUL and on a half of a surrogate pair. */
	static boolean isStorable(String text) {
		return text.indexOf('\0') < 0 && StandardCharsets.UTF_8.newEncoder().canEncode(text);
	}

}
