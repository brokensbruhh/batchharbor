package io.github.brokensbruhh.batchharbor.masking;

import java.time.Duration;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;

class SecretMaskerTests {

	private final SecretMasker masker = new SecretMasker(List.of(" IBAN ", "", "a.b"));

	@ParameterizedTest
	@ValueSource(strings = { "password", "dbPassword", "API_TOKEN", "client-secret", "accessKey", "customerIban",
			"Authorization", "idJwt", "sessionCookie", "keystorePassphrase" })
	void recognizesSensitiveNames(String name) {
		assertThat(this.masker.isSensitive(name)).isTrue();
	}

	@ParameterizedTest
	@ValueSource(strings = { "date", "batch", "total", "axb" })
	void leavesOrdinaryNames(String name) {
		assertThat(this.masker.isSensitive(name)).isFalse();
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
			login failed, password=hunter2, retry        | login failed, password=******, retry
			{"apiKey": "abc def", "id": 5}               | {"apiKey": ******, "id": 5}
			jdbc:postgresql://app:p4ss@db:5432/x         | jdbc:postgresql://app:******@db:5432/x
			jdbc:mysql://db/x?user=a&password=b&ssl=true | jdbc:mysql://db/x?user=a&password=******&ssl=true
			Authorization: Bearer eyJhbGciOi.J9-x_y      | Authorization: Bearer ******
			access_token : 'q w'                         | access_token : ******
			iban=KZ123                                   | iban=******
			rejected eyJhbGciOi.eyJzdWIi.c2ln, retry      | rejected ******, retry
			unsigned eyJhbGciOi.eyJzdWIi. was sent       | unsigned ****** was sent
			Authorization: abc123 rejected               | Authorization: ****** rejected
			{"Authorization":"Digest abc", "id": 5}      | {"Authorization":"Digest ******", "id": 5}
			headers {Authorization=[Basic YWJj]}         | headers {Authorization=[Basic ******]}
			Cookie: SESSION=abc; theme=dark              | Cookie: ******
			{"cookie": "SESSION=abc", "id": 5}           | {"cookie": ******, "id": 5}
			passphrase=abc jwt=x.y                       | passphrase=****** jwt=******
			ftp://app:p4/s?s@files/x                     | ftp://app:******@files/x
			""")
	void hidesSecretsInText(String text, String expected) {
		assertThat(this.masker.maskText(text, List.of())).isEqualTo(expected);
	}

	@ParameterizedTest
	@ValueSource(strings = { "duplicate key: 5", "Payment 31200 has no IBAN", "http://host:8080/a@b", "http://host:8080?to=a@b",
			"jdbc:postgresql://a:5432,b:5432/x?user=me@corp", "class com.acme.eyJob.Step.run",
			"Duplicate entry 'x' for key 'PRIMARY'", "token expired" })
	void keepsUsefulText(String text) {
		assertThat(this.masker.maskText(text, List.of())).isEqualTo(text);
	}

	@Test
	void hidesKnownValuesButNotVeryShortOnes() {
		assertThat(this.masker.maskText("user s3cr3t$1 rejected 12 times", List.of("s3cr3t$1", "12")))
			.isEqualTo("user ****** rejected 12 times");
		assertThat(this.masker.maskText(null, List.of())).isNull();
	}

	@Test
	void longTextsDoNotSlowItDown() {
		for (String part : List.of("password", "://", "a", "token = ", "://a:", "\"", "bearer ", "eyJ", "eyJaaaaa.",
				"authorization: ", "cookie=a; ", ";", "://a:b/")) {
			assertTimeoutPreemptively(Duration.ofSeconds(2),
					() -> assertThatNoException().isThrownBy(() -> this.masker.maskText(part.repeat(2500), List.of())));
		}
	}

}
