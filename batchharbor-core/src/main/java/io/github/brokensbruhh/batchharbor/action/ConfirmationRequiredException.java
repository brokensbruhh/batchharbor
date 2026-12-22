package io.github.brokensbruhh.batchharbor.action;

/**
 * The action is risky and the user has not confirmed it.
 */
public class ConfirmationRequiredException extends ActionRejectedException {

	public ConfirmationRequiredException(String warning) {
		super(warning);
	}

}
