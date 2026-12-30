package io.github.brokensbruhh.batchharbor.web;

import java.io.IOException;
import java.security.Principal;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

import io.github.brokensbruhh.batchharbor.action.ActionDecision;
import io.github.brokensbruhh.batchharbor.action.ActionRecord;
import io.github.brokensbruhh.batchharbor.action.ActionRejectedException;
import io.github.brokensbruhh.batchharbor.action.ActionRequest;
import io.github.brokensbruhh.batchharbor.action.ActionService;
import io.github.brokensbruhh.batchharbor.action.ActionType;
import io.github.brokensbruhh.batchharbor.action.AuditRepository;
import io.github.brokensbruhh.batchharbor.action.ConfirmationRequiredException;
import io.github.brokensbruhh.batchharbor.action.ExecutionNotFoundException;
import io.github.brokensbruhh.batchharbor.query.ExecutionDetails;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.Page;
import tools.jackson.core.JacksonException;

import org.springframework.http.HttpStatus;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

/**
 * Mutating action endpoints and audit log queries.
 */
public class ActionApi {

	/**
	 * Another site cannot send this header unless the host application allows it with CORS. So it
	 * also protects from CSRF when the protection of Spring Security is turned off.
	 */
	private static final String KEY_HEADER = "Idempotency-Key";

	/** Browsers send it over HTTPS and to localhost, and a page cannot change it. */
	private static final String SITE_HEADER = "Sec-Fetch-Site";

	private static final Set<String> OWN_SITE = Set.of("same-origin", "none");

	private static final Pattern VALID_KEY = Pattern.compile("[A-Za-z0-9_-]{8,64}");

	private static final int MAX_BODY_SIZE = 10_000;

	private final ActionService actions;

	private final AuditRepository audit;

	private final ExecutionQueryRepository queries;

	private final ConsoleAccess access;

	public ActionApi(ActionService actions, AuditRepository audit, ExecutionQueryRepository queries,
			ConsoleAccess access) {
		this.actions = actions;
		this.audit = audit;
		this.queries = queries;
		this.access = access;
	}

	ServerResponse session(ServerRequest request) {
		String denial = this.access.actionDenial(request);
		// Spring Security keeps the token in the HTTP session and would create one for every request
		// without a cookie.
		ApiModel.Csrf csrf = (denial == null) ? CsrfTokens.of(request) : null;
		return JsonResponses.ok(new ApiModel.Session(request.principal().map(Principal::getName).orElse(null),
				denial == null, denial, csrf));
	}

	/** Decisions of the policy, corrected for the rights of this user. */
	List<ActionDecision> decisions(ServerRequest request, ExecutionDetails execution) {
		String denial = this.access.actionDenial(request);
		List<ActionDecision> decisions = this.actions.decisions(execution);
		return (denial == null) ? decisions
				: decisions.stream()
					.map((it) -> it.allowed() ? new ActionDecision(it.type(), false, denial, null, null) : it)
					.toList();
	}

	ServerResponse execute(ServerRequest request) {
		boolean ownSite = request.headers()
			.header(SITE_HEADER)
			.stream()
			.allMatch((it) -> OWN_SITE.contains(it.toLowerCase(Locale.ROOT)));
		if (!ownSite) {
			return JsonResponses.problem(HttpStatus.FORBIDDEN, "Another site may not control jobs", null);
		}
		String denial = this.access.actionDenial(request);
		if (denial != null) {
			return JsonResponses.problem(HttpStatus.FORBIDDEN, denial, null);
		}
		String key = request.headers().firstHeader(KEY_HEADER);
		if (key == null || !VALID_KEY.matcher(key).matches()) {
			throw new ApiException(HttpStatus.BAD_REQUEST, "Header '" + KEY_HEADER
					+ "' is required: a new random value for every click, 8 to 64 letters, digits, '-' or '_'");
		}
		long id = RequestParams.pathId(request);
		ApiModel.ActionBody body = readBody(request);
		String user = request.principal().map(Principal::getName).orElseThrow();
		try {
			ActionRecord result = this.actions
				.execute(new ActionRequest(key, id, body.type(), user, body.reason(), body.confirmation()));
			return switch (result.status()) {
				case IN_PROGRESS -> JsonResponses.accepted(ApiModel.Action.of(result));
				case SUCCEEDED, FAILED -> JsonResponses.ok(ApiModel.Action.of(result));
				case REJECTED -> JsonResponses.problem(HttpStatus.CONFLICT, String.valueOf(result.message()),
						"rejected");
			};
		}
		catch (ExecutionNotFoundException ex) {
			throw new ApiException(HttpStatus.NOT_FOUND, ex.getMessage());
		}
		catch (ConfirmationRequiredException ex) {
			return JsonResponses.problem(HttpStatus.CONFLICT, ex.getMessage(), "confirmation-required");
		}
		catch (ActionRejectedException ex) {
			return JsonResponses.problem(HttpStatus.CONFLICT, ex.getMessage(), "rejected");
		}
	}

	private static ApiModel.ActionBody readBody(ServerRequest request) {
		try {
			byte[] body = request.servletRequest().getInputStream().readNBytes(MAX_BODY_SIZE + 1);
			if (body.length > MAX_BODY_SIZE) {
				throw new ApiException(HttpStatus.CONTENT_TOO_LARGE, "The request is too large");
			}
			ApiModel.ActionBody action = JsonResponses.MAPPER.readValue(body, ApiModel.ActionBody.class);
			if (action != null && action.type() != null) {
				if (action.reason() != null && !RequestParams.isStorable(action.reason())) {
					throw new ApiException(HttpStatus.BAD_REQUEST, "The reason has characters that cannot be stored");
				}
				return action;
			}
		}
		catch (IOException | JacksonException ex) {
			// Reported below.
		}
		throw new ApiException(HttpStatus.BAD_REQUEST, "Expected JSON like {\"type\": \"RESTART\"}, where type is one of "
				+ List.of(ActionType.values()));
	}

	ServerResponse action(ServerRequest request) {
		return this.audit.find(request.pathVariable("key"))
			.map((it) -> JsonResponses.ok(ApiModel.Action.of(it)))
			.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "No such action"));
	}

	ServerResponse journal(ServerRequest request) {
		Long executionId = RequestParams.param(request, "execution", Long::valueOf, null);
		Long cursor = RequestParams.param(request, "cursor", Long::valueOf, null);
		Page<ActionRecord> page = this.audit.findPage(executionId, cursor, RequestParams.pageSize(request));
		Set<Long> executions = page.items().stream().map(ActionRecord::executionId).collect(Collectors.toSet());
		return JsonResponses.ok(new ApiModel.ActionList(page.items().stream().map(ApiModel.Action::of).toList(),
				this.queries.findJobNames(executions), page.nextCursor()));
	}

}
