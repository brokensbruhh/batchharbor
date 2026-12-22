package io.github.brokensbruhh.batchharbor.demo;

import jakarta.servlet.http.HttpServletRequest;

import org.springframework.boot.autoconfigure.condition.ConditionalOnWebApplication;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;
import org.springframework.web.servlet.view.RedirectView;

/**
 * Start page of the demo. Its button does what a developer would do in a real incident: it
 * removes the cause, so that a restart in the console succeeds.
 */
@RestController
@ConditionalOnWebApplication
class DemoPage {

	private static final String PAGE = """
			<!doctype html>
			<html lang="en">
			<meta charset="utf-8">
			<meta name="viewport" content="width=device-width">
			<title>BatchHarbor demo</title>
			<style>
			  :root { color-scheme: light dark }
			  body { max-width: 62ch; margin: 48px auto; padding: 0 16px; font: 16px/1.6 system-ui, sans-serif }
			  li { margin: 12px 0 }
			  button { padding: 6px 14px; font: inherit; cursor: pointer }
			</style>
			<h1>BatchHarbor demo</h1>
			<p>This application runs batch jobs, and some of them went wrong. Fix them in
			  <a href="batchharbor">the console</a>. You need the user <code>operator</code>.</p>
			<ol>
			  <li><b>importPayments</b> failed: a payment has no IBAN. Repair the file, then restart the job.
			    It goes on from the place where it failed.
			    <form method="post" action="fix-payments">
			      <input type="hidden" name="{csrfName}" value="{csrfToken}">
			      {fix}
			    </form></li>
			  <li><b>settleOrders</b> is stuck: its node died halfway. Recover the job, then restart it.</li>
			  <li><b>buildReports</b> is running. Stop it, then restart it.</li>
			  <li><b>syncCatalog</b> failed in one of eight partitions. A restart repeats only that one, but its
			    supplier is always down.</li>
			</ol>
			</html>
			""";

	private static final String OPERATOR = "BATCHHARBOR_OPERATOR";

	private final JdbcTemplate jdbc;

	DemoPage(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	@GetMapping(path = "/", produces = MediaType.TEXT_HTML_VALUE)
	String page(CsrfToken csrf, HttpServletRequest request) {
		Long broken = this.jdbc.queryForObject("SELECT COUNT(*) FROM DEMO_BROKEN_PAYMENT", Long.class);
		String button = request.isUserInRole(OPERATOR) ? "<button>Repair the payment file</button>"
				: "Sign in as <code>operator</code> to repair the file.";
		String fix = (broken != null && broken > 0) ? button : "The payment file is repaired.";
		return PAGE.replace("{csrfName}", csrf.getParameterName())
			.replace("{csrfToken}", csrf.getToken())
			.replace("{fix}", fix);
	}

	@PostMapping("/fix-payments")
	RedirectView fixPayments(HttpServletRequest request) {
		if (!request.isUserInRole(OPERATOR)) {
			throw new ResponseStatusException(HttpStatus.FORBIDDEN);
		}
		this.jdbc.update("DELETE FROM DEMO_BROKEN_PAYMENT");
		return new RedirectView("/", true);
	}

}
