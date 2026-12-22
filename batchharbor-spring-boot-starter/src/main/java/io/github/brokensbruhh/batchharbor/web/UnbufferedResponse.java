package io.github.brokensbruhh.batchharbor.web;

import java.io.IOException;

import jakarta.servlet.ServletException;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.jspecify.annotations.Nullable;

import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatusCode;
import org.springframework.util.MultiValueMap;
import org.springframework.web.servlet.ModelAndView;
import org.springframework.web.servlet.function.ServerResponse;

/**
 * Asks nginx and similar proxies not to hold the messages of a stream back. The headers of a
 * stream are read-only in Spring, so this one is set on the way out.
 */
record UnbufferedResponse(ServerResponse stream) implements ServerResponse {

	@Override
	public HttpStatusCode statusCode() {
		return this.stream.statusCode();
	}

	@Override
	public HttpHeaders headers() {
		return this.stream.headers();
	}

	@Override
	public MultiValueMap<String, Cookie> cookies() {
		return this.stream.cookies();
	}

	@Override
	public @Nullable ModelAndView writeTo(HttpServletRequest request, HttpServletResponse response, Context context)
			throws ServletException, IOException {
		response.setHeader("X-Accel-Buffering", "no");
		response.setHeader("Cache-Control", "no-cache, no-transform");
		return this.stream.writeTo(request, response, context);
	}

}
