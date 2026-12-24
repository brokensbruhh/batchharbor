package io.github.brokensbruhh.batchharbor.demo;

import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.batch.core.configuration.annotation.StepScope;
import org.springframework.batch.core.job.Job;
import org.springframework.batch.core.job.builder.JobBuilder;
import org.springframework.batch.core.repository.JobRepository;
import org.springframework.batch.core.step.builder.StepBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.transaction.PlatformTransactionManager;

/**
 * Handles ten payments. May skip two bad ones and asks the bank again if it does not answer.
 */
@Configuration
class UnreliableJob {

	static final int PAYMENTS = 10;

	/** Payments that the processor does not accept. */
	static volatile Set<Long> withoutIban = Set.of();

	/** Payments that the writer cannot save. */
	static volatile Set<Long> refused = Set.of();

	/** How many more times the bank does not answer for a payment. */
	static final Map<Long, Integer> silence = new ConcurrentHashMap<>();

	static void reset() {
		withoutIban = Set.of();
		refused = Set.of();
		silence.clear();
	}

	@Bean
	Job unreliable(JobRepository jobRepository, PlatformTransactionManager transactionManager,
			NumberReader tenPayments) {
		return new JobBuilder("unreliable", jobRepository)
			.start(new StepBuilder("pay", jobRepository).<Long, Long>chunk(5)
				.transactionManager(transactionManager)
				.reader(tenPayments)
				.processor(UnreliableJob::askTheBank)
				.writer((chunk) -> chunk.forEach(UnreliableJob::save))
				.faultTolerant()
				.skip(IllegalArgumentException.class)
				.skipLimit(2)
				.retry(IllegalStateException.class)
				.retryLimit(3)
				.build())
			.build();
	}

	@Bean
	@StepScope
	NumberReader tenPayments() {
		return new NumberReader(PAYMENTS);
	}

	private static Long askTheBank(Long payment) {
		if (withoutIban.contains(payment)) {
			throw new IllegalArgumentException("Payment " + payment + " has no IBAN");
		}
		if (silence.getOrDefault(payment, 0) > 0) {
			silence.merge(payment, -1, Integer::sum);
			throw new IllegalStateException("The bank did not answer for payment " + payment);
		}
		return payment;
	}

	private static void save(Long payment) {
		if (refused.contains(payment)) {
			throw new IllegalArgumentException("Payment " + payment + " is already paid");
		}
	}

}
