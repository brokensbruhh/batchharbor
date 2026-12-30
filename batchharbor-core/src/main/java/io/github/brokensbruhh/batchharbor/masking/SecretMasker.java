package io.github.brokensbruhh.batchharbor.masking;

import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.MatchResult;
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
			"(?:api|private)[-_]?key", "credential", "passphrase", "jwt");

	/** Shorter values would turn ordinary words and numbers of a text into asterisks. */
	private static final int MIN_VALUE_LENGTH = 4;

	/**
	 * The password may have a slash or even an at sign, but {@code //host:8080/a@b},
	 * {@code //a:5432,b:5432/x?user=a@b} and {@code //[::1]/a@b} have no password. Oracle has its own
	 * form: {@code jdbc:oracle:thin:user/password@host}.
	 */
	private static final Pattern URL_PASSWORD = Pattern
		.compile("(://(?!\\[)[^\\s/:@]*:|jdbc:oracle:\\w+:[^\\s/@]+/)(?!\\d{1,5}(?:,[^\\s/?@]*)?[/?])"
				+ "[^\\s@]{1,2048}+(?:@[^\\s/@?,]{1,2048}+){0,5}(?=@)");

	/**
	 * In a URL or a connection string a name with "key" really means a key. The signature is the
	 * secret part of a temporary link to a file in Azure ("sig"), Amazon S3 or Google Cloud.
	 */
	private static final Pattern QUERY = Pattern
		.compile("(?i)([?&;](?:sig|auth|[\\w.-]{0,40}(?:key|signature))=)[^\\s&;\"'<>]+");

	private static final String END_OF_WORD = "(?![\\w~+/=-]|\\.\\w)";

	/**
	 * Errors often say "Basic authentication" or "basic constraints". The key of Basic is Base64 and
	 * almost never looks like a word. The key of Bearer may be any text.
	 */
	private static final Pattern BEARER = Pattern
		.compile("(?i)(\\b(?:bearer\\s+(?!(?:authentication|authorization|credentials?)" + END_OF_WORD + ")"
				+ "|basic\\s+(?!(?-i:[A-Z]?[a-z]++|[A-Z]++)" + END_OF_WORD + ")))[A-Za-z0-9._~+/=-]{8,}");

	/** Three to five parts, and the first one is JSON in Base64. */
	private static final Pattern JWT = Pattern
		.compile("(?<![\\w-])eyJ[\\w-]{5,}\\.[\\w-]*\\.[\\w-]*(?:\\.[\\w-]*){0,2}");

	private static final String WORD = "[^\\s,;\"'\\]}]++";

	/** For example, response="6629", and in JSON response=\"6629\". */
	private static final String FIELD = "[\\w.-]{1,40}=(?:\\\\{0,3}\"(?=[^\\s,;\\]})])[^\"\r\n]*+\"?+|[^\\s,\"'\\]}]*+)";

	/** There may be two such headers in one line. The name of the second one is not a key. */
	private static final String NEXT_HEADER = "[\\W&&\\S]{0,5}[\\w-]{0,40}authorization[\"']?\\s{0,5}[=:]";

	/**
	 * A scheme, and after it a word or, as in Digest, a list of fields. A scheme that is not well
	 * known is hidden too, because it may be a key without any scheme.
	 */
	private static final Pattern AUTHORIZATION = Pattern
		.compile("(?i)(authorization[\"']?\\s{0,5}[=:]\\h{0,5}[\\[\"']{0,2})"
				+ "(?:((?:bearer|basic|digest|negotiate)\\h{1,5})|" + WORD + "\\h{1,5}(?!" + NEXT_HEADER + "))?"
				+ "(?:(?=[\\w.-]{1,40}=[\\w\"\\\\])" + FIELD + "(?:\\h{0,5},\\h{0,5}(?!" + NEXT_HEADER + ")"
				+ FIELD + ")*+|" + WORD + ")(?=(\\h?))");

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
				"(?i)((?:" + words + ")[\\w.-]{0,40}[\"']?\\s{0,5}[=:]\\s{0,5})"
						+ "(\"(?:[^\"\\\\]|\\\\.)*+\"|'[^']*'|[^\\s,;&)}\\]]+)");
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
		// The longest first: one value may be the beginning of another.
		for (String secret : secrets.stream().sorted(Comparator.comparingInt(String::length).reversed()).toList()) {
			if (secret.length() >= MIN_VALUE_LENGTH) {
				result = result.replace(secret, MASK);
			}
		}
		result = replaceSecondPart(URL_PASSWORD, result);
		result = replaceSecondPart(QUERY, result);
		result = JWT.matcher(result).replaceAll(MASK);
		result = replaceSecondPart(BEARER, result);
		result = AUTHORIZATION.matcher(result).replaceAll(SecretMasker::hideAuthorization);
		result = replaceSecondPart(COOKIE, result);
		return replaceSecondPart(this.assignment, result);
	}

	/**
	 * An error is masked when it is saved and again when it is shown. If more text follows, one mask
	 * would then look like a scheme, and the next word like a key.
	 */
	private static String hideAuthorization(MatchResult header) {
		String scheme = header.group(2);
		if (scheme == null) {
			scheme = header.group(3).isEmpty() ? "" : MASK + " ";
		}
		return Matcher.quoteReplacement(header.group(1) + scheme + MASK);
	}

	private static String replaceSecondPart(Pattern pattern, String text) {
		return pattern.matcher(text).replaceAll("$1" + Matcher.quoteReplacement(MASK));
	}

}
