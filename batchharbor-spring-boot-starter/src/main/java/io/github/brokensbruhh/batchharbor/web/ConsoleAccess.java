package io.github.brokensbruhh.batchharbor.web;

import org.jspecify.annotations.Nullable;

import org.springframework.web.servlet.function.ServerRequest;

/**
 * Read and action access checks using the Servlet API so any host security framework is supported.
 *
 * @param secured whether Spring Security is active (when false, read access is unrestricted)
 * @param viewerRole role required for read access
 * @param operatorRole role required for mutating actions (also grants read access)
 * @param actionsDisabledReason global disable reason for actions, or null if enabled
 */
public record ConsoleAccess(boolean secured, String viewerRole, String operatorRole,
		@Nullable String actionsDisabledReason) {

	private static final String SIGN_IN = "Sign in to use BatchHarbor";

	/** Returns the denial reason for read access, or null if permitted. */
	@Nullable String viewDenial(ServerRequest request) {
		// The host application may have left the console open to everybody, so check the role here.
		if (!this.secured || hasRole(request, this.viewerRole) || hasRole(request, this.operatorRole)) {
			return null;
		}
		return request.principal().isEmpty() ? SIGN_IN
				: "BatchHarbor requires the role " + this.viewerRole + " or " + this.operatorRole;
	}

	/** Returns the denial reason for mutating actions, or null if permitted. */
	@Nullable String actionDenial(ServerRequest request) {
		if (this.actionsDisabledReason != null) {
			return this.actionsDisabledReason;
		}
		if (hasRole(request, this.operatorRole)) {
			return null;
		}
		return request.principal().isEmpty() ? SIGN_IN : "Actions require the role " + this.operatorRole;
	}

	private static boolean hasRole(ServerRequest request, String role) {
		return request.principal().isPresent() && request.servletRequest().isUserInRole(role);
	}

}
