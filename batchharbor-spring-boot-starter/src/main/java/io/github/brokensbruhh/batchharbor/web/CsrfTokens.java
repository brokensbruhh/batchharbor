package io.github.brokensbruhh.batchharbor.web;

import org.jspecify.annotations.Nullable;

import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.util.ClassUtils;
import org.springframework.web.servlet.function.ServerRequest;

/**
 * Gives the user interface the CSRF token of Spring Security, if it is there and turned on.
 */
final class CsrfTokens {

	private static final boolean AVAILABLE = ClassUtils
		.isPresent("org.springframework.security.web.csrf.CsrfToken", CsrfTokens.class.getClassLoader());

	private CsrfTokens() {
	}

	static ApiModel.@Nullable Csrf of(ServerRequest request) {
		return AVAILABLE ? SpringSecurity.token(request) : null;
	}

	/** Separate class: it is loaded only if Spring Security is on the classpath. */
	private static final class SpringSecurity {

		private static ApiModel.@Nullable Csrf token(ServerRequest request) {
			Object token = request.servletRequest().getAttribute(CsrfToken.class.getName());
			return (token instanceof CsrfToken it) ? new ApiModel.Csrf(it.getHeaderName(), it.getToken()) : null;
		}

	}

}
