package io.github.brokensbruhh.batchharbor.web;

import java.time.Clock;
import java.time.DateTimeException;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.temporal.ChronoUnit;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Function;

import io.github.brokensbruhh.batchharbor.masking.SecretMasker;
import io.github.brokensbruhh.batchharbor.query.ExecutionFilter;
import io.github.brokensbruhh.batchharbor.query.ExecutionQueryRepository;
import io.github.brokensbruhh.batchharbor.query.ExecutionState;
import io.github.brokensbruhh.batchharbor.query.ExecutionSummary;
import io.github.brokensbruhh.batchharbor.query.Page;
import org.apache.commons.logging.Log;
import org.apache.commons.logging.LogFactory;

import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.QueryTimeoutException;
import org.springframework.dao.RecoverableDataAccessException;
import org.springframework.dao.TransientDataAccessResourceException;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.TransactionException;
import org.springframework.web.servlet.function.RouterFunction;
import org.springframework.web.servlet.function.RouterFunctions;
import org.springframework.web.servlet.function.ServerRequest;
import org.springframework.web.servlet.function.ServerResponse;

import static io.github.brokensbruhh.batchharbor.web.JsonResponses.ok;
import static io.github.brokensbruhh.batchharbor.web.RequestParams.convert;
import static io.github.brokensbruhh.batchharbor.web.RequestParams.param;

/**
 * The HTTP API. Uses functional routes and its own JSON mapper instead of a controller: the
 * host application may rename JSON fields, wrap every response or handle every exception of
 * its controllers, and none of that may change the contract with the user interface.
 */
public class ConsoleApi {

	private static final Log logger = LogFactory.getLog(ConsoleApi.class);

	private final ExecutionQueryRepository queries;

	private final SecretMasker masker;

	private final ActionApi actions;

	private final LiveFeed live;

	private final ConsoleAccess access;

	private final Clock clock;

	public ConsoleApi(ExecutionQueryRepository queries, SecretMasker masker, ActionApi actions, LiveFeed live,
			ConsoleAccess access, Clock clock) {
		this.queries = queries;
		this.masker = masker;
		this.actions = actions;
		this.live = live;
		this.access = access;
		this.clock = clock;
	}

	/**
	 * @param consolePath path of the console, for example {@code /batchharbor}
	 */
	public RouterFunction<ServerResponse> routes(String consolePath) {
		return RouterFunctions.route()
			.path(consolePath + "/api",
					(api) -> api.GET("/session", this.actions::session)
						.add(protectedRoutes())
						.onError(ApiException.class, (ex, request) -> expectedError((ApiException) ex))
						.onError(ConsoleApi::isDatabaseLost, this::lostDatabase)
						.onError(Throwable.class, this::unexpectedError))
			.build();
	}

	/** Authenticated read and action endpoints. */
	private RouterFunction<ServerResponse> protectedRoutes() {
		return RouterFunctions.route()
			.GET("/events", (request) -> new UnbufferedResponse(this.live.stream()))
			.GET("/dashboard", (request) -> ok(this.live.current()))
			.GET("/overview", (request) -> overview())
			.GET("/jobs", (request) -> jobs())
			.GET("/executions", this::executions)
			.GET("/executions/{id}", this::execution)
			.POST("/executions/{id}/actions", this.actions::execute)
			.GET("/actions/{key}", this.actions::action)
			.GET("/audit", this.actions::journal)
			.route((request) -> true, (request) -> {
				throw new ApiException(HttpStatus.NOT_FOUND, "No such API endpoint");
			})
			.before((request) -> {
				String denial = this.access.viewDenial(request);
				if (denial != null) {
					throw new ApiException(HttpStatus.FORBIDDEN, denial);
				}
				return request;
			})
			.build();
	}

	private ServerResponse overview() {
		Instant since = this.clock.instant().minus(24, ChronoUnit.HOURS);
		return ok(new ApiModel.Overview(since, this.queries.countByState(since)));
	}

	private ServerResponse jobs() {
		return ok(this.queries.findLatestExecutionOfEachJob().stream().map(ApiModel.Execution::of).toList());
	}

	private ServerResponse executions(ServerRequest request) {
		ExecutionFilter filter = new ExecutionFilter(param(request, "job", Function.identity(), null), states(request),
				param(request, "from", ConsoleApi::toInstant, null), param(request, "to", ConsoleApi::toInstant, null));
		Page<ExecutionSummary> page = this.queries.findExecutions(filter, param(request, "cursor", Long::valueOf, null),
				RequestParams.pageSize(request));
		return ok(ApiModel.ExecutionList.of(page));
	}

	private ServerResponse execution(ServerRequest request) {
		long id = RequestParams.pathId(request);
		return this.queries.findExecution(id)
			.map((it) -> ok(ApiModel.Details.of(it, this.masker, this.actions.decisions(request, it))))
			.orElseThrow(() -> new ApiException(HttpStatus.NOT_FOUND, "Job execution " + id + " does not exist"));
	}

	/** Accepts both {@code state=FAILED&state=STUCK} and {@code state=FAILED,STUCK}. */
	private static Set<ExecutionState> states(ServerRequest request) {
		Set<ExecutionState> states = EnumSet.noneOf(ExecutionState.class);
		for (String values : request.params().getOrDefault("state", List.of())) {
			for (String value : values.split(",")) {
				if (!value.isBlank()) {
					states.add(convert("state", value.strip().toUpperCase(Locale.ROOT), ExecutionState::valueOf));
				}
			}
		}
		return states;
	}

	private static Instant toInstant(String value) {
		OffsetDateTime time = OffsetDateTime.parse(value);
		if (time.getYear() < 1 || time.getYear() > 9000) {
			throw new DateTimeException("The database does not store such dates");
		}
		return time.toInstant();
	}

	private ServerResponse expectedError(ApiException ex) {
		return JsonResponses.problem(ex.status(), ex.getMessage(), null);
	}

	/** There is no connection, or it broke, or the answer took too long. */
	private static boolean isDatabaseLost(Throwable ex) {
		return ex instanceof TransactionException || ex instanceof DataAccessResourceFailureException
				|| ex instanceof RecoverableDataAccessException || ex instanceof QueryTimeoutException
				|| ex instanceof TransientDataAccessResourceException;
	}

	private ServerResponse lostDatabase(Throwable ex, ServerRequest request) {
		// An open page repeats its requests, so without the stack trace. LiveFeed writes it once.
		Throwable cause = (ex.getCause() != null) ? ex.getCause() : ex;
		logger.warn("BatchHarbor could not handle " + request.method() + " " + request.path() + ": " + cause);
		return JsonResponses.problem(HttpStatus.SERVICE_UNAVAILABLE, LiveFeed.LOST_DATABASE, null);
	}

	private ServerResponse unexpectedError(Throwable ex, ServerRequest request) {
		// The message may contain SQL or a host name: it belongs in the log, not in the browser.
		logger.error("BatchHarbor could not handle " + request.method() + " " + request.path(), ex);
		return JsonResponses.problem(HttpStatus.INTERNAL_SERVER_ERROR, "Unexpected error, see the application log",
				null);
	}

}
