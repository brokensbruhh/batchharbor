package io.github.brokensbruhh.batchharbor.web;

import org.jspecify.annotations.Nullable;
import tools.jackson.databind.json.JsonMapper;

import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.web.servlet.function.ServerResponse;

/**
 * Writes responses with our own JSON mapper, not with the one of the host application.
 */
final class JsonResponses {

	static final JsonMapper MAPPER = JsonMapper.builder().build();

	private JsonResponses() {
	}

	static ServerResponse ok(Object body) {
		return response(HttpStatus.OK, MediaType.APPLICATION_JSON, body);
	}

	static ServerResponse accepted(Object body) {
		return response(HttpStatus.ACCEPTED, MediaType.APPLICATION_JSON, body);
	}

	static ServerResponse problem(HttpStatus status, String detail, @Nullable String code) {
		return response(status, MediaType.APPLICATION_PROBLEM_JSON,
				new ApiModel.Problem("about:blank", status.getReasonPhrase(), status.value(), detail, code));
	}

	private static ServerResponse response(HttpStatus status, MediaType contentType, Object body) {
		return ServerResponse.status(status)
			.contentType(contentType)
			.cacheControl(CacheControl.noStore())
			.body(MAPPER.writeValueAsBytes(body));
	}

}
