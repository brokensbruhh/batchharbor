package io.github.brokensbruhh.batchharbor.action;

/**
 * The action is not possible now. The message is safe to show to the user.
 */
public class ActionRejectedException extends RuntimeException {

	public ActionRejectedException(String message) {
		super(message);
	}

}
