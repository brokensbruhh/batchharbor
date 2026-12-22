package io.github.brokensbruhh.batchharbor.web;

import org.springframework.http.HttpStatus;

/**
 * An expected error whose message is safe to show to the user.
 */
class ApiException extends RuntimeException {

	private final HttpStatus status;

	ApiException(HttpStatus status, String message) {
		super(message);
		this.status = status;
	}

	HttpStatus status() {
		return this.status;
	}

}
