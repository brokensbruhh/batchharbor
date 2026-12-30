package io.github.brokensbruhh.batchharbor.node;

import java.time.Duration;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class OutagesTests {

	private final Outages outages = new Outages(Duration.ofSeconds(60));

	@Test
	void growsDuringAnOutageAndGoesBackWhenTheOthersHadTimeToReport() {
		assertThat(allowedAt(100)).isEqualTo(60);
		this.outages.failed(seconds(100));
		this.outages.failed(seconds(130));
		assertThat(allowedAt(150)).isEqualTo(60 + 50);

		this.outages.ended(seconds(400));
		this.outages.ended(seconds(410));

		assertThat(allowedAt(410)).isEqualTo(60 + 300);
		assertThat(allowedAt(459)).isEqualTo(60 + 300);
		assertThat(allowedAt(460)).isEqualTo(60);
	}

	@Test
	void forgetsOnlyTheAttemptThatSucceededInTheEnd() {
		this.outages.failed(seconds(100));
		this.outages.forget(seconds(100));
		this.outages.ended(seconds(130));
		assertThat(allowedAt(130)).isEqualTo(60);

		this.outages.failed(seconds(200));
		this.outages.failed(seconds(240));
		this.outages.forget(seconds(240));
		this.outages.ended(seconds(250));
		assertThat(allowedAt(250)).isEqualTo(60 + 50);
	}

	/** The database works 30 seconds of every 50. */
	@Test
	void countsOnlyTheOutagesWhenTheyRepeat() {
		for (int start = 0; start < 3600; start += 50) {
			this.outages.failed(seconds(start));
			this.outages.ended(seconds(start + 20));
		}
		assertThat(allowedAt(3590)).as("20 + 30 + 10 seconds of work").isEqualTo(60 + 20 + 20);
		assertThat(allowedAt(3600)).as("30 + 30 seconds of work").isEqualTo(60 + 20);
		assertThat(allowedAt(3630)).isEqualTo(60);
	}

	private long allowedAt(int second) {
		return this.outages.allowedSilence(seconds(second)).toSeconds();
	}

	private static long seconds(int count) {
		return Duration.ofSeconds(count).toNanos();
	}

}
