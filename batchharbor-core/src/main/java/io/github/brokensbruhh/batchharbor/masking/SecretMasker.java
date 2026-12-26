package io.github.brokensbruhh.batchharbor.masking;

import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import org.jspecify.annotations.Nullable;

/**
 * Hides secrets in job parameters and error texts. It recognizes names and common notations,
 * so it cannot catch everything: secrets do not belong in job parameters.
 */
public class SecretMasker {

	public static final String MASK = "******";

	private static final List<String> SENSITIVE_NAMES = List.of("password", "passwd", "pwd", "secret", "token", "key",
			"credential", "passphrase", "jwt", "authorization", "cookie");

	/** Without "key": "duplicate key: 5" is the most useful part of an error. */
	private static final List<String> SENSITIVE_WORDS_IN_TEXT = List.of("password", "passwd", "pwd", "secret", "token",
			"api[-_]?key", "credential", "passphrase", "jwt");

	/** Shorter values would turn ordinary words and numbers of a text into asterisks. */
	private static final int MIN_VALUE_LENGTH = 4;

	/** The password may have a slash, but {@code //host:8080/a@b} has no password. */
	private static final Pattern URL_PASSWORD = Pattern
		.compile("(://[^\\s/:@]*:)(?!\\d{1,5}[/,?])[^\\s@]{1,200}(?=@)");

	private static final Pattern BEARER = Pattern.compile("(?i)(\\b(?:bearer|basic)\\s+)[A-Za-z0-9._~+/=-]{8,}");

	/** Three to five parts, and the first one is JSON in Base64. */
	private static final Pattern JWT = Pattern
		.compile("(?<![\\w-])eyJ[\\w-]{5,}\\.[\\w-]*\\.[\\w-]*(?:\\.[\\w-]*){0,2}");

	private static final Pattern AUTHORIZATION = Pattern
		.compile("(?i)(authorization[\"']?\\s{0,5}[=:]\\s{0,5}[\\[\"']{0,2}(?:(?:bearer|basic|digest|negotiate)\\s+)?)"
				+ "[^\\s,;\"'\\]}]+");

	private static final Pattern COOKIE = Pattern
		.compile("(?i)(cookies?[\"']?\\s{0,5}[=:]\\s{0,5})(?:\"[^\"]*\"|'[^']*'|[^\\s;,]++(?:;\\s{0,5}[^\\s;,]++)*+)");

	private final List<String> sensitiveNames;

	private final Pattern assignment;

	public SecretMasker(Collection<String> additionalNames) {
		List<String> additional = additionalNames.stream()
			.map((it) -> it.strip().toLowerCase(Locale.ROOT))
			.filter((it) -> !it.isEmpty())
			.toList();
		this.sensitiveNames = Stream.concat(SENSITIVE_NAMES.stream(), additional.stream()).toList();
		String words = Stream.concat(SENSITIVE_WORDS_IN_TEXT.stream(), additional.stream().map(Pattern::quote))
			.collect(Collectors.joining("|"));
		this.assignment = Pattern.compile(
				"(?i)((?:" + words + ")[\\w.-]{0,40}[\"']?\\s{0,5}[=:]\\s{0,5})(\"[^\"]*\"|'[^']*'|[^\\s,;&)}\\]]+)");
	}

	public boolean isSensitive(String parameterName) {
		String name = parameterName.toLowerCase(Locale.ROOT);
		return this.sensitiveNames.stream().anyMatch(name::contains);
	}

	/**
	 * Masks a text.
	 * @param secrets known secret values, for example those of sensitive parameters
	 */
	public @Nullable String maskText(@Nullable String text, Collection<String> secrets) {
		if (text == null) {
			return null;
		}
		String result = text;
		for (String secret : secrets) {
			if (secret.length() >= MIN_VALUE_LENGTH) {
				result = result.replace(secret, MASK);
			}
		}
		result = replaceSecondPart(URL_PASSWORD, result);
		result = JWT.matcher(result).replaceAll(MASK);
		result = replaceSecondPart(BEARER, result);
		result = replaceSecondPart(AUTHORIZATION, result);
		result = replaceSecondPart(COOKIE, result);
		return replaceSecondPart(this.assignment, result);
	}

	private static String replaceSecondPart(Pattern pattern, String text) {
		return pattern.matcher(text).replaceAll("$1" + Matcher.quoteReplacement(MASK));
	}

}
