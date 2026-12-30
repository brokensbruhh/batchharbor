package io.github.brokensbruhh.batchharbor.node;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Iterator;

import org.jspecify.annotations.Nullable;

/**
 * Remembers when this node could not write its heartbeats. The database was probably down, so
 * the other nodes could not write theirs, and this time does not count as their silence. The
 * times are from {@code System.nanoTime()}.
 */
class Outages {

	private final long staleAfter;

	private final Deque<Outage> past = new ArrayDeque<>();

	private @Nullable Long start;

	Outages(Duration staleAfter) {
		this.staleAfter = staleAfter.toNanos();
	}

	/**
	 * @param attemptStart the heartbeat before it was fine, so the database worked until then
	 */
	synchronized void failed(long attemptStart) {
		if (this.start == null) {
			this.start = attemptStart;
		}
	}

	/** The same attempt has succeeded without the pool, so the database works. */
	synchronized void forget(long attemptStart) {
		if (this.start != null && this.start == attemptStart) {
			this.start = null;
		}
	}

	synchronized void ended(long now) {
		if (this.start != null) {
			this.past.addFirst(new Outage(this.start, now));
			this.start = null;
			// To drop the old outages: without the console nothing else calls this method.
			allowedSilence(now);
		}
	}

	/** Goes back in time until the database has worked for {@code staleAfter} in total. */
	synchronized Duration allowedSilence(long now) {
		long silence = this.staleAfter + ((this.start != null) ? now - this.start : 0);
		for (Iterator<Outage> outages = this.past.iterator(); outages.hasNext();) {
			Outage outage = outages.next();
			if (now - outage.end() < silence) {
				silence += outage.end() - outage.start();
			}
			else {
				outages.remove();
			}
		}
		return Duration.ofNanos(silence);
	}

	private record Outage(long start, long end) {
	}

}
